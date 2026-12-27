'use strict';
/* Turns a picture of the screen into a small JPEG. In a worker, because a page in the background has to wait a second for that. */
onmessage = async ({ data: { id, raw, w, q } }) => {
  try {
    const b = await createImageBitmap(new Blob([raw], { type: 'image/bmp' })), k = Math.min(1, w / b.width), c = new OffscreenCanvas(Math.round(b.width * k), Math.round(b.height * k)), x = c.getContext('2d');
    x.imageSmoothingQuality = 'medium'; x.drawImage(b, 0, 0, c.width, c.height); b.close(); const jpeg = await (await c.convertToBlob({ type: 'image/jpeg', quality: q })).arrayBuffer();
    postMessage({ id, jpeg, w: c.width, h: c.height }, [jpeg]);
  } catch (e) { postMessage({ id, err: e.message }); }
};
