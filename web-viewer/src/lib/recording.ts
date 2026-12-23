import type { VideoQuality } from './api'

/** Megabits per second, as in docs/CONTROL_API.md. */
const BITRATE: Record<VideoQuality, number> = { '720p': 3, '1080p': 6, '1440p': 11, '4K': 20 }

/** How long clips of this quality can be until they fill the space. */
export function clipMinutes(quality: VideoQuality, gigabytes: number): number {
  return Math.round((gigabytes * 8000) / BITRATE[quality] / 60)
}

export function describeSpace(quality: VideoQuality, gigabytes: number): string {
  const minutes = clipMinutes(quality, gigabytes)
  const time = minutes < 120 ? `${minutes} minutes` : `${Math.round(minutes / 60)} hours`
  return `${quality} fills ${gigabytes} GB in about ${time} of clips.`
}
