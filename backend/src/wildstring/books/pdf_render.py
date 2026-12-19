"""Render one PDF page at a time in a short-lived process with a seekable input file."""

import sys

import pypdfium2 as pdfium


def main():
    with pdfium.PdfDocument(sys.stdin.buffer) as document:
        count = len(document)
        if not 1 <= count <= 5000:
            sys.exit(2)
        if len(sys.argv) == 1:
            print(count)
            return
        page = document[int(sys.argv[1])]
        edge = 2304 if not sys.argv[2:] else 540
        scale = edge / max(page.get_size())
        bitmap = page.render(scale=scale)
        bitmap.to_pil().convert("RGB").save(sys.stdout.buffer, "JPEG", quality=91)


if __name__ == "__main__":
    main()
