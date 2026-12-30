// Writes COUNT images x 5 densities of incompressible noise, and a module that
// requires them all. usage: node repro/generate-images.mjs [count] [basePx]
import { mkdirSync, rmSync, writeFileSync } from "node:fs";
import { crc32, deflateSync } from "node:zlib";

const count = Number(process.argv[2] ?? 40);
const base = Number(process.argv[3] ?? 100);
const dir = new URL("../assets/density/", import.meta.url);
rmSync(dir, { recursive: true, force: true });
mkdirSync(dir, { recursive: true });

let seed = 1;
const random = () => {
  seed ^= seed << 13;
  seed ^= seed >>> 17;
  seed ^= seed << 5;
  return seed & 0xff;
};
const chunk = (type, data) => {
  const body = Buffer.concat([Buffer.from(type), data]);
  const length = Buffer.alloc(4);
  length.writeUInt32BE(data.length);
  const crc = Buffer.alloc(4);
  crc.writeUInt32BE(crc32(body));
  return Buffer.concat([length, body, crc]);
};
const png = (size) => {
  const header = Buffer.alloc(13);
  header.writeUInt32BE(size, 0);
  header.writeUInt32BE(size, 4);
  header.set([8, 2, 0, 0, 0], 8); // 8-bit RGB
  const raw = Buffer.alloc(size * (size * 3 + 1));
  for (let i = 0; i < raw.length; i++)
    raw[i] = i % (size * 3 + 1) === 0 ? 0 : random();
  return Buffer.concat([
    Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]),
    chunk("IHDR", header),
    chunk("IDAT", deflateSync(raw)),
    chunk("IEND", Buffer.alloc(0)),
  ]);
};

const requires = [];
for (let i = 0; i < count; i++) {
  const name = `img_${String(i).padStart(3, "0")}`;
  for (const scale of [1, 1.5, 2, 3, 4])
    writeFileSync(
      new URL(`${name}${scale === 1 ? "" : `@${scale}x`}.png`, dir),
      png(Math.round(base * scale)),
    );
  requires.push(`  require("../assets/density/${name}.png"),`);
}
writeFileSync(
  new URL("../src/densityImages.js", import.meta.url),
  `module.exports = [\n${requires.join("\n")}\n];\n`,
);
console.log(`${count} images x 5 densities, @1x = ${base}px`);
