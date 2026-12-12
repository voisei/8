//go:build !windows

package main

func ensureFirewall()    {}
func setupFirewall() int { return 0 }
