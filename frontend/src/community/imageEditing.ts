/**
 * 图片处理的几何与编码工具。先中和 JPEG EXIF 再显式变换一次，避免浏览器自动方向与手工校正重复。
 * CropModel 保存工作区坐标；sourceArea 转回原图选区，导出不把裁剪框、阴影或控制点画进图片。
 */
export const COMMUNITY_IMAGE_LIMIT = 10 * 1024 * 1024;
export type Rect = { x: number; y: number; width: number; height: number };
export type ImageSource = {
  canvas: HTMLCanvasElement;
  name: string;
  type: "image/png" | "image/jpeg";
  orientation: number;
};
export const clamp = (value: number, min: number, max: number) =>
  Math.max(min, Math.min(max, value));

/** Neutralize EXIF in a private byte copy before decoding, then apply its transform once. */
/**
 * 读取JPEG的EXIF方向，并在私有字节副本中把方向归一，防止浏览器再自动旋转。
 */
function jpegOrientation(bytes: Uint8Array): number {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  let orientation = 1,
    found = false,
    offset = 2;
  while (offset + 4 <= bytes.length) {
    if (bytes[offset] !== 0xff) break;
    while (bytes[offset] === 0xff) offset++;
    const marker = bytes[offset++];
    if (marker === 0xda || marker === 0xd9) break;
    if (marker === 0x01 || (marker >= 0xd0 && marker <= 0xd7)) continue;
    if (offset + 2 > bytes.length) break;
    const length = view.getUint16(offset, false),
      end = offset + length;
    if (length < 2 || end > bytes.length) break;
    const start = offset + 2;
    if (
      marker === 0xe1 &&
      length >= 16 &&
      String.fromCharCode(...bytes.subarray(start, start + 6)) === "Exif\0\0"
    ) {
      const tiff = start + 6,
        little = view.getUint16(tiff, false) === 0x4949;
      if (
        (little || view.getUint16(tiff, false) === 0x4d4d) &&
        view.getUint16(tiff + 2, little) === 42
      ) {
        const directory = tiff + view.getUint32(tiff + 4, little);
        if (directory >= tiff + 8 && directory + 2 <= end) {
          const count = view.getUint16(directory, little);
          for (let i = 0; i < count; i++) {
            const entry = directory + 2 + i * 12;
            if (entry + 12 > end) break;
            if (
              view.getUint16(entry, little) === 0x0112 &&
              view.getUint16(entry + 2, little) === 3 &&
              view.getUint32(entry + 4, little) === 1
            ) {
              const value = view.getUint16(entry + 8, little);
              if (!found && value >= 1 && value <= 8) {
                orientation = value;
                found = true;
              }
              view.setUint16(entry + 8, 1, little);
            }
          }
        }
      }
    }
    offset = end;
  }
  return orientation;
}
/**
 * 把Canvas异步编码为Blob，处理编码器返回空值的失败情况。
 */
export function canvasBlob(
  canvas: HTMLCanvasElement,
  type: string,
  quality?: number,
): Promise<Blob> {
  return new Promise((resolve, reject) =>
    canvas.toBlob(
      (blob) => (blob ? resolve(blob) : reject(new Error("图片处理失败，请重试"))),
      type,
      quality,
    ),
  );
}
/**
 * 校验原文件、解码并按EXIF变换为工作画布，始终释放临时URL。
 */
export async function readCommunityImage(file: File): Promise<ImageSource> {
  if (
    !file.size ||
    file.size > COMMUNITY_IMAGE_LIMIT ||
    (!/^image\/(png|jpeg)$/.test(file.type) && !/\.(png|jpe?g)$/i.test(file.name))
  )
    throw new Error("请选择10MB以内的 PNG 或 JPEG 图片");
  const bytes = new Uint8Array(await file.arrayBuffer());
  const png = [137, 80, 78, 71, 13, 10, 26, 10].every((v, i) => bytes[i] === v),
    jpeg = bytes[0] === 255 && bytes[1] === 216 && bytes[2] === 255;
  if (!png && !jpeg) throw new Error("图片格式或内容无效，请选择 PNG 或 JPEG");
  const orientation = jpeg ? jpegOrientation(bytes) : 1;
  const type = jpeg ? "image/jpeg" : "image/png",
    url = URL.createObjectURL(new Blob([bytes], { type }));
  try {
    const image = new Image();
    image.src = url;
    await image.decode().catch(() => {
      throw new Error("图片无法解码，请重新选择");
    });
    const swapped = orientation >= 5,
      orientedWidth = swapped ? image.naturalHeight : image.naturalWidth,
      orientedHeight = swapped ? image.naturalWidth : image.naturalHeight;
    const scale = Math.min(1, 4096 / Math.max(orientedWidth, orientedHeight));
    const canvas = document.createElement("canvas");
    canvas.width = Math.max(1, Math.round(orientedWidth * scale));
    canvas.height = Math.max(1, Math.round(orientedHeight * scale));
    const ctx = canvas.getContext("2d");
    if (!ctx) throw new Error("当前浏览器无法处理图片");
    ctx.imageSmoothingQuality = "high";
    ctx.scale(canvas.width / orientedWidth, canvas.height / orientedHeight);
    const w = image.naturalWidth,
      h = image.naturalHeight;
    const transforms: Record<number, number[]> = {
      1: [1, 0, 0, 1, 0, 0],
      2: [-1, 0, 0, 1, w, 0],
      3: [-1, 0, 0, -1, w, h],
      4: [1, 0, 0, -1, 0, h],
      5: [0, 1, 1, 0, 0, 0],
      6: [0, 1, -1, 0, h, 0],
      7: [0, -1, -1, 0, h, w],
      8: [0, -1, 1, 0, 0, w],
    };
    const [a, b, c, d, e, f] = transforms[orientation];
    ctx.transform(a, b, c, d, e, f);
    ctx.drawImage(image, 0, 0);
    return { canvas, name: file.name, type, orientation };
  } finally {
    URL.revokeObjectURL(url);
  }
}
/**
 * 从原画布生成指定90度旋转后的画布，不逐次压缩原图。
 */
export function rotatedCanvas(source: HTMLCanvasElement, quarter: number) {
  if (quarter === 0) return source;
  const canvas = document.createElement("canvas"),
    swap = quarter % 2 === 1;
  canvas.width = swap ? source.height : source.width;
  canvas.height = swap ? source.width : source.height;
  const ctx = canvas.getContext("2d");
  if (!ctx) throw new Error("当前浏览器无法旋转图片");
  ctx.translate(canvas.width / 2, canvas.height / 2);
  ctx.rotate((quarter * Math.PI) / 2);
  ctx.drawImage(source, -source.width / 2, -source.height / 2);
  return canvas;
}

export type CropModel = {
  imageWidth: number;
  imageHeight: number;
  stageWidth: number;
  stageHeight: number;
  rotation: number;
  reset: number;
  zoom: number;
  offsetX: number;
  offsetY: number;
  crop: Rect;
};
/**
 * 计算图片完整放入工作区时的基础缩放比例。
 */
export function fit(
  model: Pick<CropModel, "imageWidth" | "imageHeight" | "stageWidth" | "stageHeight">,
) {
  return Math.min(
    (model.stageWidth - 32) / model.imageWidth,
    (model.stageHeight - 32) / model.imageHeight,
  );
}
/**
 * 把工作区的裁剪框坐标换算回图像坐标。
 */
export function sourceArea(model: CropModel): Rect {
  const scale = fit(model) * model.zoom;
  const x = clamp((model.crop.x - model.offsetX) / scale, 0, model.imageWidth - 1),
    y = clamp((model.crop.y - model.offsetY) / scale, 0, model.imageHeight - 1);
  return {
    x,
    y,
    width: Math.min(model.imageWidth - x, model.crop.width / scale),
    height: Math.min(model.imageHeight - y, model.crop.height / scale),
  };
}
/**
 * 建立或重排裁剪模型，尺寸/方向变化时保留有效原图选区。
 */
export function makeModel(
  width: number,
  height: number,
  stageWidth: number,
  stageHeight: number,
  rotation: number,
  reset: number,
  previous?: CropModel,
): CropModel {
  let rect: Rect = { x: 0, y: 0, width, height },
    zoom = 1;
  if (previous && previous.reset === reset) {
    rect = sourceArea(previous);
    let w = previous.imageWidth,
      h = previous.imageHeight;
    for (let i = 0; i < (rotation - previous.rotation + 4) % 4; i++) {
      rect = { x: h - rect.y - rect.height, y: rect.x, width: rect.height, height: rect.width };
      [w, h] = [h, w];
    }
    zoom = previous.zoom;
  }
  const model: CropModel = {
    imageWidth: width,
    imageHeight: height,
    stageWidth,
    stageHeight,
    rotation,
    reset,
    zoom,
    offsetX: 0,
    offsetY: 0,
    crop: rect,
  };
  const base = fit(model);
  zoom = clamp(
    Math.min(
      zoom,
      (stageWidth - 32) / (rect.width * base),
      (stageHeight - 32) / (rect.height * base),
    ),
    1,
    8,
  );
  const scale = base * zoom,
    crop = {
      x: (stageWidth - rect.width * scale) / 2,
      y: (stageHeight - rect.height * scale) / 2,
      width: rect.width * scale,
      height: rect.height * scale,
    };
  return {
    ...model,
    zoom,
    crop,
    offsetX: crop.x - rect.x * scale,
    offsetY: crop.y - rect.y * scale,
  };
}
/**
 * 限制拖动偏移，使裁剪框始终有图像覆盖。
 */
export function panModel(model: CropModel, x: number, y: number): CropModel {
  const scale = fit(model) * model.zoom,
    crop = model.crop;
  return {
    ...model,
    offsetX: clamp(x, crop.x + crop.width - model.imageWidth * scale, crop.x),
    offsetY: clamp(y, crop.y + crop.height - model.imageHeight * scale, crop.y),
  };
}
/**
 * 围绕选区中心缩放，再约束偏移以避免空白。
 */
export function zoomModel(model: CropModel, requested: number): CropModel {
  const base = fit(model),
    minimum = Math.max(
      1,
      model.crop.width / (model.imageWidth * base),
      model.crop.height / (model.imageHeight * base),
    );
  const zoom = clamp(requested, minimum, 8),
    cx = model.crop.x + model.crop.width / 2,
    cy = model.crop.y + model.crop.height / 2;
  const x = (cx - model.offsetX) / (base * model.zoom),
    y = (cy - model.offsetY) / (base * model.zoom);
  return panModel({ ...model, zoom }, cx - x * base * zoom, cy - y * base * zoom);
}
/**
 * 根据被拖动的边角更新选区，并限制最小尺寸和图像边界。
 */
export function resizeModel(model: CropModel, handle: string, dx: number, dy: number): CropModel {
  const scale = fit(model) * model.zoom,
    left = Math.max(0, model.offsetX),
    top = Math.max(0, model.offsetY),
    right = Math.min(model.stageWidth, model.offsetX + model.imageWidth * scale),
    bottom = Math.min(model.stageHeight, model.offsetY + model.imageHeight * scale);
  let x = model.crop.x,
    y = model.crop.y,
    r = x + model.crop.width,
    b = y + model.crop.height;
  const minW = Math.min(28, right - left),
    minH = Math.min(28, bottom - top);
  if (handle.includes("w")) x = clamp(x + dx, left, r - minW);
  if (handle.includes("e")) r = clamp(r + dx, x + minW, right);
  if (handle.includes("n")) y = clamp(y + dy, top, b - minH);
  if (handle.includes("s")) b = clamp(b + dy, y + minH, bottom);
  return { ...model, crop: { x, y, width: r - x, height: b - y } };
}
/**
 * 按最长边上限计算保持宽高比的导出尺寸。
 */
export function outputSize(area: Rect, maxEdge = 2048) {
  const scale = Math.min(1, maxEdge / Math.max(area.width, area.height));
  return {
    width: Math.max(1, Math.round(area.width * scale)),
    height: Math.max(1, Math.round(area.height * scale)),
  };
}
/**
 * 只把原图选中区域画到输出Canvas，不包括界面控制框。
 */
export function drawArea(
  canvas: HTMLCanvasElement,
  source: HTMLCanvasElement,
  area: Rect,
  maxEdge = 2048,
) {
  const size = outputSize(area, maxEdge);
  canvas.width = size.width;
  canvas.height = size.height;
  const ctx = canvas.getContext("2d");
  if (!ctx) throw new Error("当前浏览器无法处理图片");
  ctx.imageSmoothingQuality = "high";
  ctx.drawImage(source, area.x, area.y, area.width, area.height, 0, 0, size.width, size.height);
}
/**
 * 将最终选区编码为File，并在需要时缩小输出以满足上传体积限制。
 */
export async function editedFile(
  source: ImageSource,
  rotated: HTMLCanvasElement,
  area: Rect,
): Promise<File> {
  const canvas = document.createElement("canvas");
  let maxEdge = 2048;
  for (let attempt = 0; attempt < 7; attempt++) {
    drawArea(canvas, rotated, area, maxEdge);
    const blob = await canvasBlob(canvas, source.type, 0.92);
    if (blob.size <= COMMUNITY_IMAGE_LIMIT)
      return new File(
        [blob],
        source.type === "image/png" ? "community-image.png" : "community-image.jpg",
        { type: source.type },
      );
    maxEdge = Math.floor(maxEdge * 0.8);
  }
  throw new Error("处理后的图片仍超过10MB，请缩小裁剪区域后重试");
}
