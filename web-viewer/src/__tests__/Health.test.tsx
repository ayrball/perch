import { render, screen } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { Health } from '../components/Health'
import { normalizeStatus } from '../lib/api'
import { makeCamera, makeStatus } from '../test-utils/fixtures'

function showHealth(fields: Record<string, unknown>) {
  render(<Health
    links={[{
      camera: makeCamera(), connection: 'online', status: normalizeStatus({ ...makeStatus(), ...fields }),
      client: null, whepUrl: null, tunnel: null, applyStatus: vi.fn()
    }]}
    bar={null}
    onOpen={vi.fn()}
    onManage={vi.fn()}
  />)
}

describe('Camera health', () => {
  it('counts a confirmed recording gap and replaces standby', () => {
    showHealth({ recordingGap: true, recording: false })
    expect(screen.getByText('Not recording')).toBeDefined()
    expect(screen.getByText(/Not recording ·/)).toBeDefined()
    expect(screen.getByText(/1 needs attention/)).toBeDefined()
    expect(screen.queryByText(/Standby/)).toBeNull()
  })

  it('keeps standby for legacy cameras', () => {
    showHealth({ recording: false, recordingGap: undefined })
    expect(screen.getByText(/Standby/)).toBeDefined()
    expect(screen.getByText(/0 need attention/)).toBeDefined()
  })

  it.each([{}, { recordingGap: 'true' }, { recordingGap: false }, { paused: true, recordingGap: true },
    { recording: true, recordingGap: true }, { cameraUnavailable: true, recordingGap: true },
    { access: 'clips', recordingGap: true }, { access: 'live', recordingGap: true }])(
    'ignores invalid recording gaps %o', fields => {
      expect(normalizeStatus({ recording: false, ...fields }).recordingGap).toBe(false)
    })

  it('counts unavailable cameras and replaces standby', () => {
    showHealth({ cameraUnavailable: true, recording: false })
    expect(screen.getByText('Camera unavailable')).toBeDefined()
    expect(screen.getByText(/1 needs attention/)).toBeDefined()
    expect(screen.queryByText(/Standby/)).toBeNull()
  })

  it.each([{}, { cameraUnavailable: 'true' }, { paused: true, cameraUnavailable: true },
    { recording: true, cameraUnavailable: true }, { access: 'clips', cameraUnavailable: true },
    { access: 'live', cameraUnavailable: true }])('ignores invalid warnings %o', fields => {
    expect(normalizeStatus({ recording: false, ...fields }).cameraUnavailable).toBe(false)
  })

  it.each([
    ['camera_closed', 'camera closed'],
    ['frames_stalled', 'video frames stopped'],
    ['recording_stalled', 'recording stalled']
  ])('shows owners the attempt count and last reason for %s', (code, reason) => {
    showHealth({ autoRestarts: 2, lastAutoRestart: code })
    expect(screen.getByText('2 attempts · Last: ' + reason)).toBeDefined()
    expect(screen.queryByText(new RegExp(code))).toBeNull()
  })

  it.each([null, undefined, 'future_code'])('shows only the count for reason %s', lastAutoRestart => {
    showHealth({ autoRestarts: 1, lastAutoRestart })
    expect(screen.getByText('1 attempt')).toBeDefined()
    expect(screen.queryByText(/future_code/)).toBeNull()
  })

  it.each([{}, { autoRestarts: 0, lastAutoRestart: 'camera_closed' }, { autoRestarts: -2 }])(
    'hides the row without a positive count (%j)',
    fields => {
      showHealth(fields)
      expect(screen.queryByText('Auto restarts')).toBeNull()
    }
  )

  it.each(['live', 'clips'])('hides restart details from family with %s access', access => {
    showHealth({ access, autoRestarts: 2, lastAutoRestart: 'camera_closed' })
    expect(screen.getByText('Family camera · view only')).toBeDefined()
    expect(screen.queryByText(/Auto restarts|2 attempts|camera closed/)).toBeNull()
  })
})
