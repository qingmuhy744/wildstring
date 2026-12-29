package main

import (
	"bytes"
	"crypto/sha256"
	"fmt"
	"os"
	"path/filepath"
	"testing"
)

func TestIndependentMediaCopy(t *testing.T) {
	dir := t.TempDir()
	data := bytes.Repeat([]byte("album"), 4096)
	if err := os.WriteFile(filepath.Join(dir, "track"), data, 0400); err != nil {
		t.Fatal(err)
	}
	for _, otherDevice := range []bool{false, true} {
		t.Run(fmt.Sprintf("cross-device=%t", otherDevice), func(t *testing.T) {
			dstDir := dir
			if otherDevice {
				other, err := os.MkdirTemp("/dev/shm", "wildstring-test-")
				if err != nil {
					t.Skip("no writable secondary filesystem")
				}
				defer os.RemoveAll(other)
				dstDir = other
			}
			src, err := os.Open(filepath.Join(dir, "track"))
			if err != nil {
				t.Fatal(err)
			}
			defer src.Close()
			dst, err := os.CreateTemp(dstDir, "copy-")
			if err != nil {
				t.Fatal(err)
			}
			defer dst.Close()
			if otherDevice {
				root, err := os.OpenRoot(dir)
				if err != nil {
					t.Fatal(err)
				}
				defer root.Close()
				err = safeBookHardlink(root, "track", filepath.Join(dstDir, "linked"), src)
				if err == nil {
					t.Skip("temporary files share one mount")
				}
				if err.Error() != "hardlink_cross_device" {
					t.Fatal(err)
				}
			}
			hash := sha256.New()
			n, err := copyIndependent(dst, src, hash)
			want := sha256.Sum256(data)
			if err != nil || n != int64(len(data)) || !bytes.Equal(hash.Sum(nil), want[:]) {
				t.Fatalf("copy size or hash mismatch: n=%d err=%v", n, err)
			}
			if got, err := os.ReadFile(dst.Name()); err != nil || !bytes.Equal(got, data) {
				t.Fatalf("copy content mismatch: %v", err)
			}
			if _, err := dst.WriteAt([]byte("edit"), 0); err != nil {
				t.Fatal(err)
			}
			if got, err := os.ReadFile(src.Name()); err != nil || !bytes.Equal(got, data) {
				t.Fatalf("managed write changed source: %v", err)
			}
		})
	}
}
