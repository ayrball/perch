export interface Rect {
  left: number
  top: number
  width: number
  height: number
}

/** Where the picture is inside a video element that shows all of it (object-fit: contain). */
export function videoRect(boxWidth: number, boxHeight: number, videoWidth: number, videoHeight: number): Rect | null {
  if (!(boxWidth > 0 && boxHeight > 0 && videoWidth > 0 && videoHeight > 0)) return null
  const scale = Math.min(boxWidth / videoWidth, boxHeight / videoHeight)
  const width = videoWidth * scale
  const height = videoHeight * scale
  return { left: (boxWidth - width) / 2, top: (boxHeight - height) / 2, width, height }
}

/** A point on the page as fractions of the picture, kept inside it. */
export function pointIn(picture: Rect, x: number, y: number): { x: number; y: number } {
  const fraction = (value: number) => Math.round(Math.min(1, Math.max(0, value)) * 1000) / 1000
  return { x: fraction((x - picture.left) / picture.width), y: fraction((y - picture.top) / picture.height) }
}
