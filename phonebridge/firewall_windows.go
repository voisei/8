//go:build windows

package main

import (
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
)

const firewallRule = "PhoneBridge"

func hiddenCmd(name string, args ...string) *exec.Cmd {
	cmd := exec.Command(name, args...)
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true, CreationFlags: 0x08000000} // CREATE_NO_WINDOW
	return cmd
}

func firewallMarker() string {
	cfg, err := os.UserConfigDir()
	if err != nil {
		return ""
	}
	return filepath.Join(cfg, "PhoneBridge", "firewall.txt")
}

func ruleExists() bool {
	// netsh exits with an error when no rule has this name.
	return hiddenCmd("netsh", "advfirewall", "firewall", "show", "rule", "name="+firewallRule).Run() == nil
}

// ensureFirewall makes sure Windows Firewall lets phones on the same Wi-Fi reach us.
// Windows often marks home Wi-Fi as a "public" network, and its own pop-up only allows
// "private" networks, so phones silently can't connect. We add one rule for this program,
// limited to the local network, after the user approves the admin (UAC) prompt.
func ensureFirewall() {
	exe, err := os.Executable()
	if err != nil {
		return
	}
	marker := firewallMarker()
	if b, err := os.ReadFile(marker); err == nil && strings.TrimSpace(string(b)) == exe && ruleExists() {
		return
	}
	fmt.Println("  [방화벽] 휴대폰이 접속할 수 있게 방화벽을 설정할게요.")
	fmt.Println("           '이 앱이 디바이스를 변경할 수 있도록 허용하시겠어요?' 창이 뜨면 [예]를 눌러 주세요.")
	ps := fmt.Sprintf("Start-Process -FilePath '%s' -ArgumentList '--setup-firewall' -Verb RunAs -Wait -WindowStyle Hidden",
		strings.ReplaceAll(exe, "'", "''"))
	runErr := hiddenCmd("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", ps).Run()
	if runErr == nil && ruleExists() {
		_ = os.WriteFile(marker, []byte(exe), 0o600)
		fmt.Println("  [방화벽] 설정 완료! ✔")
		fmt.Println()
		return
	}
	fmt.Println("  [방화벽] 설정하지 못했어요. 휴대폰에서 접속이 안 되면 README의 '잘 안 될 때'를 봐 주세요.")
	fmt.Println()
}

// setupFirewall runs elevated (see ensureFirewall). It removes any old rules Windows made
// for this program (including "block" rules from pressing Cancel) and adds one allow rule.
func setupFirewall() int {
	exe, err := os.Executable()
	if err != nil {
		return 1
	}
	_ = hiddenCmd("netsh", "advfirewall", "firewall", "delete", "rule", "name=all", "program="+exe).Run()
	_ = hiddenCmd("netsh", "advfirewall", "firewall", "delete", "rule", "name="+firewallRule).Run()
	err = hiddenCmd("netsh", "advfirewall", "firewall", "add", "rule",
		"name="+firewallRule, "dir=in", "action=allow", "program="+exe,
		"enable=yes", "profile=any", "remoteip=localsubnet").Run()
	if err != nil {
		return 1
	}
	return 0
}
