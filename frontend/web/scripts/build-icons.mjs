import { readFile, writeFile } from 'node:fs/promises';
import { chromium } from '@playwright/test';

const root = new URL('../public/', import.meta.url);
const source = await readFile(new URL('favicon.svg', root), 'utf8');
const sizes = [16, 24, 32, 48, 64, 128, 256];
const appIcons = [
  ['apple-touch-icon.png', 180],
  ['icon-192.png', 192],
  ['icon-512.png', 512],
  ['icon-maskable.png', 512],
];
const browser = await chromium.launch({ headless: true });
try {
  const page = await browser.newPage();
  const pngs = await page.evaluate(
    async ({ source, sizes, appIcons }) => {
      // Rasterize the same vector for every platform. Only the launcher supplies
      // its own mask, so full-bleed exports remove the browser corner radius.
      const render = async (size, name) => {
        const svg = new DOMParser().parseFromString(source, 'image/svg+xml').documentElement;
        svg.setAttribute('width', size);
        svg.setAttribute('height', size);
        if (name) svg.querySelector('rect').removeAttribute('rx');
        const maskable = name === 'icon-maskable.png';
        if (maskable) {
          svg
            .querySelector('#horizon')
            .setAttribute('transform', 'translate(32 32) scale(.86) translate(-32 -32)');
        }
        const image = new Image();
        image.src = `data:image/svg+xml,${encodeURIComponent(svg.outerHTML)}`;
        await image.decode();
        const canvas = document.createElement('canvas');
        canvas.width = canvas.height = size;
        const context = canvas.getContext('2d');
        context.drawImage(image, 0, 0);
        const pixels = context.getImageData(0, 0, size, size).data;
        if (name && pixels.some((value, i) => i % 4 === 3 && value !== 255))
          throw new Error(`Expected opaque edges on ${name}`);
        if (
          !name &&
          ([0, size - 1, size * (size - 1), size * size - 1].some((i) => pixels[4 * i + 3] !== 0) ||
            pixels[4 * ((size / 2) * size + size / 2) + 3] !== 255)
        )
          throw new Error(`Icon alpha check failed at ${size}px`);
        if (maskable) {
          // Compare with a rendering of the background alone. No foreground
          // pixel may fall outside the central circle of radius 40%.
          svg.querySelector('#horizon').remove();
          image.src = `data:image/svg+xml,${encodeURIComponent(svg.outerHTML)}`;
          await image.decode();
          context.drawImage(image, 0, 0);
          const background = context.getImageData(0, 0, size, size).data;
          let changed = 0;
          for (let i = 0; i < pixels.length; i += 4) {
            if (pixels[i + 1] === background[i + 1]) continue;
            const x = ((i / 4) % size) + 0.5 - size / 2;
            const y = Math.floor(i / 4 / size) + 0.5 - size / 2;
            if (Math.hypot(x, y) > size * 0.4) throw new Error('Maskable icon exceeds safe zone');
            changed++;
          }
          if (!changed) throw new Error('Missing foreground');
          context.putImageData(new ImageData(pixels, size, size), 0, 0);
        }
        return canvas.toDataURL('image/png').split(',')[1];
      };
      return Promise.all([
        ...sizes.map((size) => render(size)),
        ...appIcons.map(([name, size]) => render(size, name)),
      ]);
    },
    { source, sizes, appIcons },
  );
  for (const [i, [name]] of appIcons.entries()) {
    await writeFile(new URL(name, root), Buffer.from(pngs[sizes.length + i], 'base64'));
  }
  const frames = pngs.slice(0, sizes.length).map((png) => Buffer.from(png, 'base64'));
  const header = Buffer.alloc(6 + sizes.length * 16);
  header.writeUInt16LE(1, 2);
  header.writeUInt16LE(sizes.length, 4);
  let offset = header.length;
  frames.forEach((frame, index) => {
    const start = 6 + index * 16;
    header[start] = header[start + 1] = sizes[index] === 256 ? 0 : sizes[index];
    header.writeUInt16LE(1, start + 4);
    header.writeUInt16LE(32, start + 6);
    header.writeUInt32LE(frame.length, start + 8);
    header.writeUInt32LE(offset, start + 12);
    offset += frame.length;
  });
  await writeFile(new URL('favicon.ico', root), Buffer.concat([header, ...frames]));
  process.stdout.write(`Transparent ICO generated: ${sizes.join(', ')} px\n`);
} finally {
  await browser.close();
}
