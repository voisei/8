// PhoneBridge: share clipboard text and files between a PC and a phone on the same Wi-Fi.
// Run it on the PC, then scan the QR code with the phone.
package main

import (
	"bytes"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"embed"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"image"
	_ "image/gif"
	_ "image/jpeg"
	"io"
	"io/fs"
	"mime"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	qrcode "github.com/skip2/go-qrcode"
	_ "golang.org/x/image/webp"
)

//go:embed web
var webFS embed.FS

const (
	defaultPort  = 8765
	discoveryUDP = 8766
	maxHistory   = 50
	maxTextBytes = 1 << 20
	maxImageSize = 40 << 20
	maxImages    = 10
)

type Item struct {
	ID   int64  `json:"id"`
	Kind string `json:"kind"` // "text" or "image"
	Text string `json:"text"`
	From string `json:"from"` // "pc" or "phone"
	Time int64  `json:"time"`
	W    int    `json:"w,omitempty"`
	H    int    `json:"h,omitempty"`
	Size int    `json:"size,omitempty"`
}

type FileInfo struct {
	Name  string `json:"name"`
	Size  int64  `json:"size"`
	MTime int64  `json:"mtime"`
}

type App struct {
	token    string
	instance string
	dir      string
	port     int

	mu         sync.Mutex
	items      []Item
	nextID     int64
	lastClip   string
	clipOK     bool
	uploading  map[string]bool
	changed    chan struct{}
	images     map[int64][]byte // PNG data of image items
	ownSeq     uint32           // clipboard sequence right after we wrote to it
	fakeClip   bool
	fakeBuffer string
	fakeImage  []byte
	fakeSeq    uint32
}

func main() {
	if len(os.Args) > 1 && os.Args[1] == "--setup-firewall" {
		os.Exit(setupFirewall())
	}
	app := &App{uploading: map[string]bool{}, images: map[int64][]byte{}, changed: make(chan struct{}), fakeClip: os.Getenv("PB_FAKECLIP") == "1"}
	inst := make([]byte, 6)
	_, _ = rand.Read(inst)
	app.instance = hex.EncodeToString(inst)
	var err error
	app.dir, err = sharedDir()
	if err != nil {
		fail("공유 폴더를 만들 수 없어요: %v", err)
	}
	app.token, err = loadToken()
	if err != nil {
		fail("접속 암호를 만들 수 없어요: %v", err)
	}

	ensureFirewall()

	ln, err := net.Listen("tcp", fmt.Sprintf(":%d", defaultPort))
	if err != nil {
		// Probably already running: just open the existing one.
		if alreadyRunning(app.token) {
			fmt.Println("PhoneBridge가 이미 켜져 있어요. 브라우저로 열게요!")
			openBrowser(fmt.Sprintf("http://localhost:%d/?t=%s", defaultPort, app.token))
			time.Sleep(2 * time.Second)
			return
		}
		ln, err = net.Listen("tcp", ":0")
		if err != nil {
			fail("포트를 열 수 없어요: %v", err)
		}
	}
	app.port = ln.Addr().(*net.TCPAddr).Port

	if text, err := app.readClip(); err == nil {
		app.lastClip = text
		app.clipOK = true
	}
	go app.watchClipboard()
	go app.serveDiscovery()

	mux := http.NewServeMux()
	static, _ := fs.Sub(webFS, "web")
	mux.Handle("/", noCache(http.FileServer(http.FS(static))))
	mux.HandleFunc("/api/state", app.auth(app.handleState))
	mux.HandleFunc("/api/text", app.auth(app.handleText))
	mux.HandleFunc("/api/wait", app.auth(app.handleWait))
	mux.HandleFunc("/api/clipimage", app.auth(app.handleClipImage))
	mux.HandleFunc("/api/clipimg", app.auth(app.handleClipImg))
	if app.fakeClip {
		mux.HandleFunc("/api/debug/clip", app.auth(app.handleDebugClip))
	}
	mux.HandleFunc("/api/upload", app.auth(app.handleUpload))
	mux.HandleFunc("/api/file", app.auth(app.handleFile))
	mux.HandleFunc("/api/delete", app.auth(app.handleDelete))
	mux.HandleFunc("/api/clear-history", app.auth(app.handleClearHistory))
	mux.HandleFunc("/api/open-folder", app.auth(app.handleOpenFolder))
	mux.HandleFunc("/api/links", app.auth(app.handleLinks))
	mux.HandleFunc("/api/qr.png", app.auth(app.handleQR))

	local := fmt.Sprintf("http://localhost:%d/?t=%s", app.port, app.token)
	fmt.Println("==============================================")
	fmt.Println("  PhoneBridge (폰 <-> PC 클립보드 & 파일)")
	fmt.Println("==============================================")
	fmt.Println()
	fmt.Println("  PC 화면:   " + local)
	for _, ip := range lanIPs() {
		fmt.Printf("  휴대폰:    http://%s:%d/?t=%s\n", ip, app.port, app.token)
	}
	fmt.Println()
	fmt.Println("  받은 파일 폴더: " + app.dir)
	fmt.Println()
	fmt.Println("  * 이 창을 닫으면 프로그램이 꺼져요.")
	fmt.Println("  * 방화벽 창이 뜨면 '허용'을 눌러 주세요.")
	fmt.Println()

	go func() {
		time.Sleep(400 * time.Millisecond)
		if os.Getenv("PB_NOBROWSER") != "1" {
			openBrowser(local)
		}
	}()

	srv := &http.Server{Handler: mux, ReadHeaderTimeout: 20 * time.Second}
	if err := srv.Serve(ln); err != nil {
		fail("서버 오류: %v", err)
	}
}

func fail(format string, a ...any) {
	fmt.Printf("\n[오류] "+format+"\n\n엔터를 누르면 닫혀요.\n", a...)
	fmt.Scanln()
	os.Exit(1)
}

// ---------- setup helpers ----------

func sharedDir() (string, error) {
	home, err := os.UserHomeDir()
	if err != nil {
		return "", err
	}
	dir := filepath.Join(home, "Downloads", "PhoneBridge")
	return dir, os.MkdirAll(dir, 0o755)
}

func loadToken() (string, error) {
	cfg, err := os.UserConfigDir()
	if err != nil {
		return "", err
	}
	dir := filepath.Join(cfg, "PhoneBridge")
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return "", err
	}
	path := filepath.Join(dir, "token.txt")
	if b, err := os.ReadFile(path); err == nil {
		if t := strings.TrimSpace(string(b)); len(t) >= 12 {
			return t, nil
		}
	}
	buf := make([]byte, 12)
	if _, err := rand.Read(buf); err != nil {
		return "", err
	}
	t := base64.RawURLEncoding.EncodeToString(buf)
	return t, os.WriteFile(path, []byte(t), 0o600)
}

func alreadyRunning(token string) bool {
	c := http.Client{Timeout: 2 * time.Second}
	resp, err := c.Get(fmt.Sprintf("http://localhost:%d/api/state?t=%s", defaultPort, token))
	if err != nil {
		return false
	}
	resp.Body.Close()
	return resp.StatusCode == 200
}

func lanIPs() []string {
	type cand struct {
		ip    string
		score int
	}
	var out []cand
	ifaces, _ := net.Interfaces()
	for _, ifc := range ifaces {
		if ifc.Flags&net.FlagUp == 0 || ifc.Flags&net.FlagLoopback != 0 {
			continue
		}
		name := strings.ToLower(ifc.Name)
		virtual := false
		for _, k := range []string{"vethernet", "virtualbox", "vmware", "vbox", "docker", "wsl", "hyper-v", "loopback", "tailscale", "zerotier", "veth", "br-"} {
			if strings.Contains(name, k) {
				virtual = true
			}
		}
		addrs, _ := ifc.Addrs()
		for _, a := range addrs {
			ipnet, ok := a.(*net.IPNet)
			if !ok {
				continue
			}
			ip4 := ipnet.IP.To4()
			if ip4 == nil || ip4.IsLinkLocalUnicast() {
				continue
			}
			score := 0
			switch {
			case ip4[0] == 192 && ip4[1] == 168:
				score = 30
			case ip4[0] == 10:
				score = 20
			case ip4[0] == 172 && ip4[1] >= 16 && ip4[1] <= 31:
				score = 10
			}
			if strings.Contains(name, "wi-fi") || strings.Contains(name, "wlan") || strings.Contains(name, "wireless") {
				score += 5
			}
			if virtual {
				score -= 100
			}
			out = append(out, cand{ip4.String(), score})
		}
	}
	sort.SliceStable(out, func(i, j int) bool { return out[i].score > out[j].score })
	ips := make([]string, 0, len(out))
	for _, c := range out {
		ips = append(ips, c.ip)
	}
	return ips
}

func openBrowser(url string) {
	var cmd *exec.Cmd
	switch runtime.GOOS {
	case "windows":
		cmd = exec.Command("rundll32", "url.dll,FileProtocolHandler", url)
	case "darwin":
		cmd = exec.Command("open", url)
	default:
		cmd = exec.Command("xdg-open", url)
	}
	_ = cmd.Start()
}

func openFolder(dir string) error {
	switch runtime.GOOS {
	case "windows":
		return exec.Command("explorer", dir).Start()
	case "darwin":
		return exec.Command("open", dir).Start()
	default:
		return exec.Command("xdg-open", dir).Start()
	}
}

// ---------- clipboard ----------

func (a *App) readClip() (string, error) {
	if a.fakeClip {
		a.mu.Lock()
		defer a.mu.Unlock()
		return a.fakeBuffer, nil
	}
	return sysReadText()
}

func (a *App) writeClip(s string) error {
	if a.fakeClip {
		a.mu.Lock()
		a.fakeBuffer, a.fakeImage = s, nil
		a.fakeSeq++
		a.mu.Unlock()
		return nil
	}
	return sysWriteText(s)
}

// clipSeq changes every time anything is copied. 0 means "unknown" (non-Windows).
func (a *App) clipSeq() uint32 {
	if a.fakeClip {
		a.mu.Lock()
		defer a.mu.Unlock()
		return a.fakeSeq
	}
	return sysClipSeq()
}

func (a *App) readImage() ([]byte, error) {
	if a.fakeClip {
		a.mu.Lock()
		defer a.mu.Unlock()
		return a.fakeImage, nil
	}
	return sysReadImage()
}

func (a *App) writeImage(pngBytes []byte, img image.Image) error {
	if a.fakeClip {
		a.mu.Lock()
		a.fakeImage, a.fakeBuffer = pngBytes, ""
		a.fakeSeq++
		a.mu.Unlock()
		return nil
	}
	return sysWriteImage(pngBytes, img)
}

// markOwnWrite remembers that the current clipboard content was written by us,
// so the watcher does not send it back as a new copy.
func (a *App) markOwnWrite() {
	seq := a.clipSeq()
	a.mu.Lock()
	a.ownSeq = seq
	a.mu.Unlock()
}

func (a *App) watchClipboard() {
	lastSeq := a.clipSeq()
	for {
		time.Sleep(600 * time.Millisecond)
		seq := a.clipSeq()
		if seq != 0 && seq == lastSeq {
			continue
		}
		a.mu.Lock()
		own := seq != 0 && seq == a.ownSeq
		a.mu.Unlock()
		if own {
			lastSeq = seq
			continue
		}
		text, err := a.readClip()
		if err == nil && strings.TrimSpace(text) != "" {
			lastSeq = seq
			a.mu.Lock()
			a.clipOK = true
			if text != a.lastClip {
				a.lastClip = text
				if len(text) <= maxTextBytes {
					a.addItemLocked(text, "pc")
				}
			}
			a.mu.Unlock()
			continue
		}
		if err == nil {
			a.mu.Lock()
			a.clipOK = true
			a.mu.Unlock()
		}
		if seq == 0 {
			continue // cannot tell when an image is copied without a sequence number
		}
		pngBytes, imgErr := a.readImage()
		if imgErr != nil {
			continue // clipboard busy: try again next round (lastSeq not updated)
		}
		lastSeq = seq
		if len(pngBytes) == 0 || len(pngBytes) > maxImageSize {
			continue
		}
		cfg, _, err := image.DecodeConfig(bytes.NewReader(pngBytes))
		if err != nil {
			continue
		}
		a.mu.Lock()
		a.lastClip = ""
		a.addImageLocked(pngBytes, cfg.Width, cfg.Height, "pc")
		a.mu.Unlock()
	}
}

func (a *App) addImageLocked(pngBytes []byte, w, h int, from string) {
	a.nextID++
	id := a.nextID
	a.images[id] = pngBytes
	a.items = append(a.items, Item{ID: id, Kind: "image", From: from, Time: time.Now().UnixMilli(), W: w, H: h, Size: len(pngBytes)})
	a.trimLocked()
}

// trimLocked keeps the history short and only the newest images in memory.
func (a *App) trimLocked() {
	if len(a.items) > maxHistory {
		a.items = a.items[len(a.items)-maxHistory:]
	}
	keep := map[int64]bool{}
	count := 0
	for i := len(a.items) - 1; i >= 0; i-- {
		if a.items[i].Kind == "image" && count < maxImages {
			keep[a.items[i].ID] = true
			count++
		}
	}
	for id := range a.images {
		if !keep[id] {
			delete(a.images, id)
		}
	}
	close(a.changed) // wake up everyone waiting in /api/wait
	a.changed = make(chan struct{})
}

func (a *App) addItemLocked(text, from string) {
	a.nextID++
	a.items = append(a.items, Item{ID: a.nextID, Kind: "text", Text: text, From: from, Time: time.Now().UnixMilli()})
	a.trimLocked()
}

// handleWait is used by the Android app: it blocks until there are items newer than
// "since" (or 25 seconds pass). A different "inst" means the PC program restarted,
// so the app gets the current position without replaying old items.
func (a *App) handleWait(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	since, err := strconv.ParseInt(q.Get("since"), 10, 64)
	if err != nil {
		since = -1
	}
	inst := q.Get("inst")
	timer := time.NewTimer(25 * time.Second)
	defer timer.Stop()
	for {
		a.mu.Lock()
		last := a.nextID
		if inst != a.instance || since < 0 || since > last {
			a.mu.Unlock()
			writeJSON(w, map[string]any{"instance": a.instance, "last": last, "items": []Item{}})
			return
		}
		out := []Item{}
		for _, it := range a.items {
			if it.ID > since {
				out = append(out, it)
			}
		}
		ch := a.changed
		a.mu.Unlock()
		if len(out) > 0 || last > since {
			writeJSON(w, map[string]any{"instance": a.instance, "last": last, "items": out})
			return
		}
		select {
		case <-ch:
		case <-timer.C:
			writeJSON(w, map[string]any{"instance": a.instance, "last": last, "items": []Item{}})
			return
		case <-r.Context().Done():
			return
		}
	}
}

// handleClipImage receives an image copied on the phone and puts it on the PC clipboard.
func (a *App) handleClipImage(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "POST only", http.StatusMethodNotAllowed)
		return
	}
	data, err := io.ReadAll(io.LimitReader(r.Body, maxImageSize+1))
	if err != nil || len(data) == 0 || len(data) > maxImageSize {
		http.Error(w, "image too large or empty", http.StatusRequestEntityTooLarge)
		return
	}
	img, format, err := image.Decode(bytes.NewReader(data))
	if err != nil {
		http.Error(w, "unsupported image", http.StatusUnsupportedMediaType)
		return
	}
	pngBytes := data
	if format != "png" {
		if pngBytes, err = encodePNG(img); err != nil {
			http.Error(w, "cannot convert image", http.StatusInternalServerError)
			return
		}
	}
	from := "phone"
	if isLocal(r) {
		from = "pc"
	}
	clipErr := a.writeImage(pngBytes, img)
	if clipErr == nil {
		a.markOwnWrite()
	}
	b := img.Bounds()
	a.mu.Lock()
	a.lastClip = ""
	a.addImageLocked(pngBytes, b.Dx(), b.Dy(), from)
	a.mu.Unlock()
	writeJSON(w, map[string]any{"ok": true, "clipboard": clipErr == nil})
}

// handleClipImg serves the PNG of an image item.
func (a *App) handleClipImg(w http.ResponseWriter, r *http.Request) {
	id, _ := strconv.ParseInt(r.URL.Query().Get("id"), 10, 64)
	a.mu.Lock()
	data, ok := a.images[id]
	a.mu.Unlock()
	if !ok {
		http.NotFound(w, r)
		return
	}
	disp := "inline"
	if r.URL.Query().Get("dl") == "1" {
		disp = "attachment"
	}
	w.Header().Set("Content-Type", "image/png")
	w.Header().Set("Content-Disposition", contentDisposition(disp, fmt.Sprintf("clipboard-%d.png", id)))
	w.Header().Set("Content-Length", strconv.Itoa(len(data)))
	w.Write(data)
}

// handleDebugClip (test mode only) pretends the user copied something on the PC.
func (a *App) handleDebugClip(w http.ResponseWriter, r *http.Request) {
	data, _ := io.ReadAll(io.LimitReader(r.Body, maxImageSize))
	a.mu.Lock()
	if r.URL.Query().Get("kind") == "image" {
		a.fakeImage, a.fakeBuffer = data, ""
	} else {
		a.fakeBuffer, a.fakeImage = string(data), nil
	}
	a.fakeSeq++
	a.mu.Unlock()
	writeJSON(w, map[string]any{"ok": true})
}

func tokenHash(token string) string {
	sum := sha256.Sum256([]byte("pb:" + token))
	return hex.EncodeToString(sum[:])[:16]
}

// serveDiscovery answers the Android app's Wi-Fi broadcast so it can find the PC
// again when the PC's address changes. It only answers phones that know the token.
func (a *App) serveDiscovery() {
	pc, err := net.ListenPacket("udp4", fmt.Sprintf(":%d", discoveryUDP))
	if err != nil {
		return
	}
	defer pc.Close()
	want := "PBDISCOVER:" + tokenHash(a.token)
	reply := []byte(fmt.Sprintf("PBHERE:%d", a.port))
	buf := make([]byte, 256)
	for {
		n, addr, err := pc.ReadFrom(buf)
		if err != nil {
			time.Sleep(time.Second)
			continue
		}
		if strings.TrimSpace(string(buf[:n])) == want {
			_, _ = pc.WriteTo(reply, addr)
		}
	}
}

// ---------- HTTP ----------

func noCache(h http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		h.ServeHTTP(w, r)
	})
}

func (a *App) auth(h http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		t := r.Header.Get("X-Token")
		if t == "" {
			t = r.URL.Query().Get("t")
		}
		if subtle.ConstantTimeCompare([]byte(t), []byte(a.token)) != 1 {
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		w.Header().Set("Cache-Control", "no-store")
		h(w, r)
	}
}

func isLocal(r *http.Request) bool {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return false
	}
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	_ = json.NewEncoder(w).Encode(v)
}

func (a *App) listFiles() []FileInfo {
	entries, _ := os.ReadDir(a.dir)
	files := []FileInfo{}
	a.mu.Lock()
	defer a.mu.Unlock()
	for _, e := range entries {
		if e.IsDir() || strings.HasPrefix(e.Name(), ".") || a.uploading[e.Name()] {
			continue
		}
		info, err := e.Info()
		if err != nil {
			continue
		}
		files = append(files, FileInfo{Name: e.Name(), Size: info.Size(), MTime: info.ModTime().UnixMilli()})
	}
	sort.Slice(files, func(i, j int) bool { return files[i].MTime > files[j].MTime })
	return files
}

func (a *App) handleState(w http.ResponseWriter, r *http.Request) {
	files := a.listFiles()
	a.mu.Lock()
	items := make([]Item, len(a.items))
	copy(items, a.items)
	clipOK := a.clipOK
	a.mu.Unlock()
	writeJSON(w, map[string]any{
		"items":    items,
		"files":    files,
		"clipOK":   clipOK,
		"isLocal":  isLocal(r),
		"instance": a.instance,
		"folder":   a.dir,
	})
}

func (a *App) handleText(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "POST only", http.StatusMethodNotAllowed)
		return
	}
	var body struct {
		Text string `json:"text"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, maxTextBytes+1024)).Decode(&body); err != nil {
		http.Error(w, "bad request", http.StatusBadRequest)
		return
	}
	if strings.TrimSpace(body.Text) == "" {
		http.Error(w, "empty", http.StatusBadRequest)
		return
	}
	from := "phone"
	if isLocal(r) {
		from = "pc"
	}
	err := a.writeClip(body.Text)
	if err == nil {
		a.markOwnWrite()
	}
	a.mu.Lock()
	if err == nil {
		a.lastClip = body.Text // so the watcher does not add it twice
	}
	a.addItemLocked(body.Text, from)
	a.mu.Unlock()
	writeJSON(w, map[string]any{"ok": true, "clipboard": err == nil})
}

var winReserved = map[string]bool{"CON": true, "PRN": true, "AUX": true, "NUL": true,
	"COM1": true, "COM2": true, "COM3": true, "COM4": true, "COM5": true, "COM6": true, "COM7": true, "COM8": true, "COM9": true,
	"LPT1": true, "LPT2": true, "LPT3": true, "LPT4": true, "LPT5": true, "LPT6": true, "LPT7": true, "LPT8": true, "LPT9": true}

func safeName(name string) string {
	name = strings.ReplaceAll(name, "\\", "/")
	name = filepath.Base(name)
	var b strings.Builder
	for _, r := range name {
		if r < 32 || strings.ContainsRune(`<>:"/\|?*`, r) {
			b.WriteRune('_')
		} else {
			b.WriteRune(r)
		}
	}
	name = strings.Trim(b.String(), " .")
	if name == "" {
		name = "file"
	}
	base := strings.ToUpper(strings.TrimSuffix(name, filepath.Ext(name)))
	if winReserved[base] {
		name = "_" + name
	}
	if len(name) > 180 {
		ext := filepath.Ext(name)
		if len(ext) > 20 {
			ext = ""
		}
		name = name[:180-len(ext)] + ext
	}
	return name
}

// createUnique creates a new file named like name, adding " (1)", " (2)" ... if needed.
func (a *App) createUnique(name string) (*os.File, string, error) {
	ext := filepath.Ext(name)
	stem := strings.TrimSuffix(name, ext)
	for i := 0; i < 1000; i++ {
		cand := name
		if i > 0 {
			cand = fmt.Sprintf("%s (%d)%s", stem, i, ext)
		}
		f, err := os.OpenFile(filepath.Join(a.dir, cand), os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o644)
		if err == nil {
			return f, cand, nil
		}
		if !errors.Is(err, os.ErrExist) {
			return nil, "", err
		}
	}
	return nil, "", errors.New("too many files with the same name")
}

func (a *App) handleUpload(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "POST only", http.StatusMethodNotAllowed)
		return
	}
	mr, err := r.MultipartReader()
	if err != nil {
		http.Error(w, "bad request", http.StatusBadRequest)
		return
	}
	saved := []string{}
	for {
		part, err := mr.NextPart()
		if err == io.EOF {
			break
		}
		if err != nil {
			http.Error(w, "upload interrupted", http.StatusBadRequest)
			return
		}
		if part.FileName() == "" {
			part.Close()
			continue
		}
		f, final, err := a.createUnique(safeName(part.FileName()))
		if err != nil {
			http.Error(w, "cannot save: "+err.Error(), http.StatusInternalServerError)
			return
		}
		a.mu.Lock()
		a.uploading[final] = true
		a.mu.Unlock()
		_, copyErr := io.Copy(f, part)
		closeErr := f.Close()
		a.mu.Lock()
		delete(a.uploading, final)
		a.mu.Unlock()
		if copyErr != nil || closeErr != nil {
			os.Remove(filepath.Join(a.dir, final))
			http.Error(w, "upload failed", http.StatusInternalServerError)
			return
		}
		saved = append(saved, final)
	}
	writeJSON(w, map[string]any{"ok": true, "saved": saved})
}

func (a *App) resolve(name string) (string, bool) {
	if name == "" || name != filepath.Base(name) || strings.ContainsAny(name, `/\`) || strings.HasPrefix(name, ".") {
		return "", false
	}
	p := filepath.Join(a.dir, name)
	st, err := os.Stat(p)
	if err != nil || st.IsDir() {
		return "", false
	}
	return p, true
}

func (a *App) handleFile(w http.ResponseWriter, r *http.Request) {
	name := r.URL.Query().Get("name")
	p, ok := a.resolve(name)
	if !ok {
		http.NotFound(w, r)
		return
	}
	f, err := os.Open(p)
	if err != nil {
		http.NotFound(w, r)
		return
	}
	defer f.Close()
	st, _ := f.Stat()
	disp := "attachment"
	if r.URL.Query().Get("inline") == "1" {
		disp = "inline"
	}
	w.Header().Set("Content-Disposition", contentDisposition(disp, name))
	if ct := mime.TypeByExtension(filepath.Ext(name)); ct != "" {
		w.Header().Set("Content-Type", ct)
	} else {
		w.Header().Set("Content-Type", "application/octet-stream")
	}
	http.ServeContent(w, r, name, st.ModTime(), f)
}

// contentDisposition gives an ASCII fallback name plus the exact UTF-8 name (RFC 6266).
func contentDisposition(disp, name string) string {
	var fb strings.Builder
	for _, r := range name {
		if r < 0x20 || r > 0x7e || r == '"' || r == '\\' || r == '%' {
			fb.WriteRune('_')
		} else {
			fb.WriteRune(r)
		}
	}
	return fmt.Sprintf(`%s; filename="%s"; filename*=UTF-8''%s`, disp, fb.String(), rfc5987(name))
}

func rfc5987(s string) string {
	const ok = "!#$&+-.^_`|~"
	var b strings.Builder
	for _, c := range []byte(s) {
		if (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || strings.IndexByte(ok, c) >= 0 {
			b.WriteByte(c)
		} else {
			fmt.Fprintf(&b, "%%%02X", c)
		}
	}
	return b.String()
}

func (a *App) handleDelete(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "POST only", http.StatusMethodNotAllowed)
		return
	}
	var body struct {
		Name string `json:"name"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 4096)).Decode(&body); err != nil {
		http.Error(w, "bad request", http.StatusBadRequest)
		return
	}
	p, ok := a.resolve(body.Name)
	if !ok {
		http.NotFound(w, r)
		return
	}
	if err := os.Remove(p); err != nil {
		http.Error(w, "cannot delete", http.StatusInternalServerError)
		return
	}
	writeJSON(w, map[string]any{"ok": true})
}

func (a *App) handleClearHistory(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "POST only", http.StatusMethodNotAllowed)
		return
	}
	a.mu.Lock()
	a.items = nil
	a.images = map[int64][]byte{}
	a.mu.Unlock()
	writeJSON(w, map[string]any{"ok": true})
}

func (a *App) handleOpenFolder(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost || !isLocal(r) {
		http.Error(w, "forbidden", http.StatusForbidden)
		return
	}
	if err := openFolder(a.dir); err != nil {
		http.Error(w, "cannot open", http.StatusInternalServerError)
		return
	}
	writeJSON(w, map[string]any{"ok": true})
}

func (a *App) phoneURL(ip string) string {
	return fmt.Sprintf("http://%s:%d/?t=%s", ip, a.port, a.token)
}

func (a *App) handleLinks(w http.ResponseWriter, r *http.Request) {
	links := []map[string]string{}
	for _, ip := range lanIPs() {
		links = append(links, map[string]string{"ip": ip, "url": a.phoneURL(ip)})
	}
	writeJSON(w, map[string]any{"links": links})
}

func (a *App) handleQR(w http.ResponseWriter, r *http.Request) {
	ip := r.URL.Query().Get("ip")
	valid := false
	for _, x := range lanIPs() {
		if x == ip {
			valid = true
		}
	}
	if !valid {
		http.NotFound(w, r)
		return
	}
	png, err := qrcode.Encode(a.phoneURL(ip), qrcode.Medium, 320)
	if err != nil {
		http.Error(w, "qr error", http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", "image/png")
	w.Write(png)
}
