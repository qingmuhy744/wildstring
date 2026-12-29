package main

import (
	"os"

	"golang.org/x/sys/unix"
)

// cloneFile operates on an empty destination. The filesystem, not st_dev,
// decides whether the two files can share extents.
func cloneFile(dst, src *os.File) (bool, error) {
	err := unix.IoctlFileClone(int(dst.Fd()), int(src.Fd()))
	switch err {
	case nil:
		return true, nil
	case unix.EXDEV, unix.EOPNOTSUPP, unix.ENOTTY, unix.ENOSYS, unix.EINVAL:
		return false, nil
	default:
		return false, os.NewSyscallError("FICLONE", err)
	}
}
