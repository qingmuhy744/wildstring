"""Render a preview or a bounded detail of one PDF page in a short-lived process."""

import ctypes
import json
import sys

import pypdfium2 as pdfium
import pypdfium2.raw as pdfium_c


def text_lines(page):
    """Use the same display rotation and crop box as the rendered page. Never return text."""
    text = page.get_textpage()
    bounds = []
    width, height = page.get_size()
    for index in range(min(text.count_rects(), 4096)):
        left, bottom, right, top = text.get_rect(index)
        corners = []
        for x, y in ((left, top), (right, bottom)):
            px, py = ctypes.c_int(), ctypes.c_int()
            pdfium_c.FPDF_PageToDevice(page, 0, 0, 100000, 100000, 0, x, y, px, py)
            corners.append((px.value / 100000, py.value / 100000))
        x0, x1 = sorted((corners[0][0], corners[1][0]))
        y0, y1 = sorted((corners[0][1], corners[1][1]))
        if not (0 <= x0 < x1 <= 1 and 0 <= y0 < y1 <= 1):
            continue
        # Some PDF producers return one box per glyph. Merge adjacent runs on
        # the same line without bridging gaps between columns or table cells.
        if bounds:
            a, b, c, d = bounds[-1]
            overlap = min(d, y1) - max(b, y0)
            gap = max(a - x1, x0 - c) * width
            if overlap >= 0.5 * min(y1 - y0, d - b) and gap < 0.8 * (d - b) * height:
                bounds[-1] = (min(a, x0), min(b, y0), max(c, x1), max(d, y1))
                continue
        bounds.append((x0, y0, x1, y1))
    print(json.dumps(bounds))


def detail(page, edge, left, top, right, bottom):
    width, height = page.get_size()
    scale = edge / max(width, height)
    # PDFium crops in page units from left, bottom, right, top. Allocate only the viewport.
    crop = (left * width, (1 - bottom) * height, (1 - right) * width, top * height)
    w = (right - left) * width * scale
    h = (bottom - top) * height * scale
    if not (0 < w <= 4096 and 0 < h <= 4096 and w * h <= 12000000):
        sys.exit(2)
    bitmap = page.render(scale=scale, crop=crop)
    bitmap.to_pil().save(sys.stdout.buffer, "PNG", compress_level=2)


def outline(document):
    entries = []
    for bookmark in document.get_toc():
        dest = bookmark.get_dest()
        if dest is None:
            continue
        index = dest.get_index()
        title = " ".join(bookmark.get_title().split())
        if title and index is not None and 0 <= index < len(document):
            entries.append({"title": title, "level": bookmark.level, "spine_index": index})
    print(json.dumps(entries))


def main():
    with pdfium.PdfDocument(sys.stdin.buffer) as document:
        count = len(document)
        if not 1 <= count <= 5000:
            sys.exit(2)
        if len(sys.argv) == 1:
            print(count)
            return
        if sys.argv[1] == "outline":
            outline(document)
            return
        page = document[int(sys.argv[1])]
        mode = sys.argv[2] if len(sys.argv) > 2 else "preview"
        if mode == "lines":
            text_lines(page)
        elif mode == "detail":
            detail(page, *map(float, sys.argv[3:]))
        else:
            edge = 540 if mode == "cover" else 2304
            bitmap = page.render(scale=edge / max(page.get_size()))
            bitmap.to_pil().convert("RGB").save(sys.stdout.buffer, "JPEG", quality=91)


if __name__ == "__main__":
    main()
