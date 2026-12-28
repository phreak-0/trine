'use strict';
/* Turns a picture of the screen into a small JPEG, and into 32 by 18 grey dots that show whether something changed.
   In a worker, because a page in the background has to wait a second for that. */
const dots = new OffscreenCanvas(32, 18).getContext('2d', { willReadFrequently: true });
onmessage = async ({ data: { id, raw, w, q, sig } }) => {
  try {
    const b = await createImageBitmap(new Blob([raw], { type: 'image/bmp' })), out = { id };
    if (sig) { dots.drawImage(b, 0, 0, 32, 18); const d = dots.getImageData(0, 0, 32, 18).data; out.sig = new Uint8Array(576); for (let i = 0; i < 576; i++) out.sig[i] = (d[i * 4] * 3 + d[i * 4 + 1] * 6 + d[i * 4 + 2]) / 10; }
    if (w) {
      const k = Math.min(1, w / b.width), c = new OffscreenCanvas(Math.round(b.width * k), Math.round(b.height * k)), x = c.getContext('2d');
      x.imageSmoothingQuality = 'medium'; x.drawImage(b, 0, 0, c.width, c.height); out.jpeg = await (await c.convertToBlob({ type: 'image/jpeg', quality: q })).arrayBuffer(); out.w = c.width; out.h = c.height;
    }
    b.close(); postMessage(out, out.jpeg ? [out.jpeg] : []);
  } catch (e) { postMessage({ id, err: e.message }); }
};
