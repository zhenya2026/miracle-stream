//go:build !windows

package main

func initHighResTimer() func() {
	return func() {}
}
