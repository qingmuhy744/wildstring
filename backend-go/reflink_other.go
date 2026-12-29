//go:build !linux

package main

import "os"

func cloneFile(dst, src *os.File) (bool, error) { return false, nil }
