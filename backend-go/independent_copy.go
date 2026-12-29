package main

import (
	"io"
	"os"
)

// Both files start at offset zero. When a digest is requested, dst is opened
// read/write so the digest describes the cloned snapshot, even if src changes.
func copyIndependent(dst, src *os.File, digest io.Writer) (int64, error) {
	cloned, err := cloneFile(dst, src)
	if err != nil {
		return 0, err
	}
	if !cloned {
		if digest != nil {
			return io.Copy(io.MultiWriter(dst, digest), src)
		}
		return io.Copy(dst, src)
	}
	if digest != nil {
		return io.Copy(digest, dst)
	}
	info, err := dst.Stat()
	if err != nil {
		return 0, err
	}
	return info.Size(), nil
}
