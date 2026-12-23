const PICTURE_ASPECT = 16 / 9
/** Layouts that show nearly the same amount of the pictures; the window shape then decides. */
const TIE = 0.75

/**
 * How many tiles each row of the wall gets. The rows always fill the window, so this picks the
 * split that cuts off the least of each picture.
 */
export function wallRows(count: number, width: number, height: number): number[] {
  if (count <= 0) return []
  const shape = width > 0 && height > 0 ? width / height : PICTURE_ASPECT
  const options = Array.from({ length: count }, (_, index) => {
    const rowCount = index + 1
    // Shorter rows come first: [1, 2] for three cameras.
    const rows = Array.from({ length: rowCount }, (_, row) => Math.floor((count + row) / rowCount))
    const visible = rows.reduce((sum, tiles) => {
      const aspect = (shape * rowCount) / tiles
      return sum + tiles * Math.min(aspect / PICTURE_ASPECT, PICTURE_ASPECT / aspect)
    }, 0)
    return { rows, visible }
  })
  const best = Math.max(...options.map(option => option.visible))
  const good = options.filter(option => option.visible >= best * TIE)
  return (shape >= 1 ? good[0] : good[good.length - 1]).rows
}

const gcd = (a: number, b: number): number => (b === 0 ? a : gcd(b, a % b))

/** One CSS grid for uneven rows: the number of columns, and how many of them each tile covers. */
export function gridSpans(rows: number[]): { columns: number; spans: number[] } {
  const columns = rows.reduce((all, tiles) => (all * tiles) / gcd(all, tiles), 1)
  return { columns, spans: rows.flatMap(tiles => Array<number>(tiles).fill(columns / tiles)) }
}
