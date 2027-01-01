export interface RecordingEntry {
  clipId: number
  clipStart: number
  clipBytes: number
  clipSeconds: number
  clipBackedUp: boolean
  recovered: boolean
  privateLocal: boolean
  driveFileId: string | null
  clipState: 'ready' | 'drive_only'
}

export interface RecordingPage {
  items: RecordingEntry[]
  nextBefore: number | null
}

export const RECORDING_LIMIT = 50

function invalid(): never {
  throw new TypeError('Invalid recordings data.')
}

function integer(value: unknown, minimum: number): number {
  if (typeof value !== 'number' || !Number.isSafeInteger(value) || value < minimum) invalid()
  return value
}

function record(value: unknown): Record<string, unknown> {
  if (!value || typeof value !== 'object' || Array.isArray(value)) invalid()
  return value as Record<string, unknown>
}

function parseEntry(raw: unknown): RecordingEntry {
  const row = record(raw)
  const { clipState, clipBackedUp, recovered, driveFileId } = row
  const privateLocal = 'privateLocal' in row ? row.privateLocal : false
  if (clipState !== 'ready' && clipState !== 'drive_only') invalid()
  if (typeof clipBackedUp !== 'boolean' || typeof recovered !== 'boolean') invalid()
  if (typeof privateLocal !== 'boolean') invalid()
  if (privateLocal && (!recovered || clipState !== 'ready' || clipBackedUp)) invalid()
  if (driveFileId !== null && (typeof driveFileId !== 'string' || !/^[A-Za-z0-9_-]{1,200}$/.test(driveFileId))) invalid()
  if (clipBackedUp !== (driveFileId !== null) || (clipState === 'drive_only' && !clipBackedUp)) invalid()

  return {
    clipId: integer(row.clipId, 1),
    clipStart: integer(row.clipStart, 1),
    clipBytes: integer(row.clipBytes, 0),
    clipSeconds: integer(row.clipSeconds, 0),
    clipState,
    clipBackedUp,
    recovered,
    privateLocal,
    driveFileId,
  }
}

/** Like Android's RecordingPage, reject the entire page if a row or cursor is invalid. */
export function parseRecordings(raw: unknown, before: number | null): RecordingPage {
  const page = record(raw)
  if (!Array.isArray(page.items) || page.items.length > RECORDING_LIMIT) invalid()
  const items: RecordingEntry[] = []
  let upperBound = before
  for (const row of page.items) {
    const entry = parseEntry(row)
    if (upperBound !== null && entry.clipId >= upperBound) invalid()
    items.push(entry)
    upperBound = entry.clipId
  }
  const nextBefore = page.nextBefore === null ? null : integer(page.nextBefore, 1)
  if (nextBefore !== null && nextBefore !== items[items.length - 1]?.clipId) invalid()
  return { items, nextBefore }
}
