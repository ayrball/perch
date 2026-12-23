import { describe, it, expect } from 'vitest'
import { dayRange, describeHours, eventLabel, filtersFor, hoursOf, mergeEvents, startOfDay } from '../lib/day'
import { clipFilename, formatBytes, formatClock } from '../lib/format'
import { gridSpans, wallRows } from '../lib/grid'
import type { EventType } from '../lib/api'
import { makeEvent } from '../test-utils/fixtures'

const at = (text: string) => new Date(text).getTime()
const HOUR = 3_600_000

describe('calendar days', () => {
  it('run in the time zone the tests expect', () => {
    expect(new Date('2026-07-01T12:00:00Z').getHours()).toBe(14)
  })

  it('go from local midnight to the next local midnight', () => {
    const { from, to } = dayRange(at('2026-12-22T15:30:00'))
    expect(from).toBe(at('2026-12-22T00:00:00'))
    expect(to).toBe(at('2026-12-23T00:00:00'))
    expect(dayRange(from)).toEqual({ from, to })
    expect(dayRange(to - 1)).toEqual({ from, to })
  })

  it('have 23 or 25 hours when the clocks change', () => {
    const spring = dayRange(at('2026-03-29T12:00:00'))
    const autumn = dayRange(at('2026-10-25T12:00:00'))
    expect((spring.to - spring.from) / HOUR).toBe(23)
    expect((autumn.to - autumn.from) / HOUR).toBe(25)
  })

  it('step over month and clock changes', () => {
    expect(startOfDay(at('2027-01-01T08:00:00'), -1)).toBe(at('2026-12-31T00:00:00'))
    expect(startOfDay(at('2026-03-29T00:00:00'), 1)).toBe(at('2026-03-30T00:00:00'))
    expect(startOfDay(at('2026-10-26T00:00:00'), -1)).toBe(at('2026-10-25T00:00:00'))
  })
})

describe('events per hour', () => {
  const range = dayRange(at('2026-12-22T12:00:00'))

  it('puts events around midnight into the right day and hour', () => {
    const hours = hoursOf(
      [
        makeEvent({ timestamp: at('2026-12-21T23:59:59.999') }),
        makeEvent({ timestamp: at('2026-12-22T00:00:00') }),
        makeEvent({ timestamp: at('2026-12-22T08:59:59.999'), type: 'PERSON' }),
        makeEvent({ timestamp: at('2026-12-22T08:10:00') }),
        makeEvent({ timestamp: at('2026-12-22T23:59:59.999') }),
        makeEvent({ timestamp: at('2026-12-23T00:00:00') })
      ],
      range
    )
    expect(hours).toHaveLength(24)
    expect(hours[0]).toEqual({ events: 1, people: 0 })
    expect(hours[8]).toEqual({ events: 2, people: 1 })
    expect(hours[23]).toEqual({ events: 1, people: 0 })
    expect(hours.reduce((sum, hour) => sum + hour.events, 0)).toBe(4)
  })

  it('counts the repeated hour of the autumn clock change in one bar', () => {
    const autumn = dayRange(at('2026-10-25T12:00:00'))
    const twoThirty = Date.UTC(2026, 9, 25, 0, 30)
    const hours = hoursOf([makeEvent({ timestamp: twoThirty }), makeEvent({ timestamp: twoThirty + HOUR })], autumn)
    expect(hours[2].events).toBe(2)
  })

  it('leaves out what the camera itself did', () => {
    const own = [makeEvent({ type: 'SYSTEM', timestamp: range.from }), makeEvent({ type: 'GREETING', timestamp: range.from })]
    expect(hoursOf(own, range)[0].events).toBe(0)
  })

  it('says the same in words', () => {
    const hours = hoursOf([makeEvent({ timestamp: at('2026-12-22T08:10:00'), type: 'FACE_STRANGER' })], range)
    expect(describeHours(hours)).toMatch(/^1 event\. Busiest hour: 0?8:00.*, with 1\. People seen in the hours from 0?8:00/)
    expect(describeHours(hoursOf([], range))).toBe('No activity.')
  })
})

describe('events of all cameras', () => {
  it('are merged newest first, and equal ids stay apart', () => {
    const merged = mergeEvents([
      { cameraId: 'a', cameraName: 'A', events: [makeEvent({ id: 7, timestamp: 30 }), makeEvent({ id: 6, timestamp: 10 })] },
      { cameraId: 'b', cameraName: 'B', events: [makeEvent({ id: 7, timestamp: 20 })] }
    ])
    expect(merged.map(event => event.key)).toEqual(['a:7', 'b:7', 'a:6'])
  })

  it('are named in plain words', () => {
    const label = (type: EventType, title = 'x', people = 0) => eventLabel({ type, title, people })
    expect(label('PERSON', 'x', 1)).toBe('Person')
    expect(label('PERSON', 'x', 2)).toBe('2 people')
    expect(label('FACE_STRANGER')).toBe('Person')
    expect(label('FACE_RECOGNIZED')).toBe('Person')
    expect(label('MOTION', 'Motion Detected')).toBe('Motion')
    expect(label('MESSAGE')).toBe('Message')
    expect(label('SYSTEM', 'Storage full')).toBe('Storage full')
  })

  it('can be filtered by the kinds that are there', () => {
    const labels = (...types: EventType[]) => filtersFor(types.map(type => makeEvent({ type }))).map(([, label]) => label)
    expect(labels('MOTION', 'FACE_STRANGER', 'MESSAGE', 'SYSTEM')).toEqual(['All', 'People', 'Motion', 'Messages'])
    expect(labels('VEHICLE', 'PET')).toEqual(['All', 'Pets', 'Vehicles'])
    expect(labels('MOTION', 'MOTION', 'GREETING')).toEqual([])
    expect(labels()).toEqual([])
  })
})

describe('wall grid', () => {
  it('fits the number of cameras and the shape of the window', () => {
    expect(wallRows(1, 1440, 900)).toEqual([1])
    expect(wallRows(2, 1440, 900)).toEqual([2])
    expect(wallRows(2, 390, 844)).toEqual([1, 1])
    expect(wallRows(3, 1440, 900)).toEqual([1, 2])
    expect(wallRows(4, 1440, 900)).toEqual([2, 2])
    expect(wallRows(4, 390, 844)).toEqual([1, 1, 1, 1])
    expect(wallRows(0, 1440, 900)).toEqual([])
  })

  it('leaves no holes', () => {
    for (let count = 1; count <= 12; count++) {
      const rows = wallRows(count, 1920, 1080)
      const { columns, spans } = gridSpans(rows)
      expect(spans).toHaveLength(count)
      expect(spans.reduce((sum, span) => sum + span, 0)).toBe(columns * rows.length)
    }
  })
})

describe('format', () => {
  it('writes times, sizes and file names', () => {
    expect([0, 9.9, 75, 3723, Number.NaN].map(formatClock)).toEqual(['0:00', '0:09', '1:15', '1:02:03', '0:00'])
    expect([0, 1023.6, 25_500_000, Number.NaN].map(formatBytes)).toEqual(['0 B', '1.0 KB', '24.3 MB', '0 B'])
    expect(clipFilename('Front door / Süd', at('2026-12-22T14:03:05'))).toBe('front-door-süd-20261222-140305.mp4')
    expect(clipFilename('!!', at('2026-12-22T14:03:05'))).toBe('camera-20261222-140305.mp4')
  })
})
