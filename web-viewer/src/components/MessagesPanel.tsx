import { useId, useRef, useState, type FormEvent } from 'react'
import { useMessages } from '../hooks/useMessages'
import { useSoundFile } from '../hooks/useSoundFile'
import { describeError, MAX_MESSAGE_LENGTH, MAX_MESSAGES, type PerchClient, type StoredMessage } from '../lib/api'
import { formatClock } from '../lib/format'
import { ConfirmDialog } from './ConfirmDialog'
import { Icon } from './Icon'
import { IconButton } from './IconButton'
import { SidePanel } from './SidePanel'

interface MessagesPanelProps {
  client: PerchClient | null
  cameraName: string
  /** This browser can't use the microphone here, so this is how to speak. */
  insteadOfTalking: boolean
  focusField: boolean
  onClose: () => void
}

export function MessagesPanel({ client, cameraName, insteadOfTalking, focusField, onClose }: MessagesPanelProps) {
  const id = useId()
  const { messages, error, reload } = useMessages(client)
  const [text, setText] = useState('')
  const [busy, setBusy] = useState(false)
  const [notice, setNotice] = useState<{ text: string; failed: boolean } | null>(null)
  const [deleting, setDeleting] = useState<StoredMessage | null>(null)
  const list = useRef<HTMLUListElement>(null)

  const run = async (command: (client: PerchClient) => Promise<void>, done: string): Promise<boolean> => {
    if (!client || client.inactive || busy) return false
    setBusy(true)
    setNotice(null)
    try {
      await command(client)
      if (client.inactive) return false
      setNotice({ text: done, failed: false })
      return true
    } catch (reason) {
      if (client.inactive) return false
      setNotice({ text: describeError(reason), failed: true })
      return false
    } finally {
      setBusy(false)
    }
  }

  const words = text.trim()
  const full = (messages?.length ?? 0) >= MAX_MESSAGES

  const say = async (event: FormEvent) => {
    event.preventDefault()
    if (words && (await run(api => api.say(words), `${cameraName} says it now.`))) setText('')
  }

  const keep = async () => {
    if (!words || !(await run(api => api.addMessage(words), 'Saved to the list.'))) return
    setText('')
    await reload()
  }

  const remove = async (message: StoredMessage) => {
    setDeleting(null)
    if (await run(api => api.deleteMessage(message.id), 'Deleted.')) await reload()
    list.current?.focus()
  }

  return (
    <SidePanel title="Messages" onClose={onClose}>
      {insteadOfTalking && (
        <p className="hint">
          A browser only lets a page use the microphone over https or on localhost, so you can't talk from here. Type
          something and the camera phone says it.
        </p>
      )}
      <form className="say" onSubmit={event => void say(event)}>
        <label htmlFor={id}>Say something</label>
        <textarea
          id={id}
          rows={2}
          maxLength={MAX_MESSAGE_LENGTH}
          value={text}
          autoFocus={focusField}
          onChange={event => setText(event.target.value)}
          onKeyDown={event => {
            if (event.key === 'Enter' && !event.shiftKey) void say(event)
          }}
        />
        <div className="button-row">
          <button type="submit" className="button primary" aria-disabled={!words || busy || !client}>
            Say it now
          </button>
          <button type="button" className="button" aria-disabled={!words || busy || !client || full} onClick={() => !full && void keep()}>
            Save to list
          </button>
        </div>
        {full && <p className="muted">The list is full. Delete a message to save another.</p>}
      </form>

      {/* Always here, so a screen reader hears what is put into it. */}
      <p role="status" className="panel-notice">
        {notice && !notice.failed ? notice.text : ''}
      </p>
      {(notice?.failed || error) && (
        <p role="alert" className="error">
          {notice?.failed ? notice.text : error}
        </p>
      )}

      {messages && (
        <ul ref={list} tabIndex={-1} className="messages" aria-label="Stored messages">
          {messages.map(message => (
            <MessageRow
              key={message.id}
              message={message}
              client={client}
              onSay={() => void run(api => api.playMessage(message.id), `${cameraName} says it now.`)}
              onDelete={() => setDeleting(message)}
            />
          ))}
          {messages.length === 0 && <li className="muted">No stored messages yet.</li>}
        </ul>
      )}
      {!messages && !error && <p className="muted">Loading</p>}

      {deleting && (
        <ConfirmDialog
          title="Delete this message?"
          text={deleting.name}
          confirm="Delete"
          onCancel={() => setDeleting(null)}
          onConfirm={() => void remove(deleting)}
        />
      )}
    </SidePanel>
  )
}

interface MessageRowProps {
  message: StoredMessage
  client: PerchClient | null
  onSay: () => void
  onDelete: () => void
}

function MessageRow({ message, client, onSay, onDelete }: MessageRowProps) {
  return (
    <li>
      <button className="message-say" aria-label={`Say on the camera: ${message.name}`} onClick={onSay}>
        <Icon name="listen" size={20} />
        <span>
          {message.name}
          {message.text === null && <span className="muted"> {formatClock(message.seconds)}</span>}
        </span>
      </button>
      {message.text === null && client && <VoicePreview message={message} client={client} />}
      <IconButton icon="trash" label={`Delete ${message.name}`} className="plain" onClick={onDelete} />
    </li>
  )
}

function VoicePreview({ message, client }: { message: StoredMessage; client: PerchClient }) {
  const { state, toggle } = useSoundFile(signal => client.getMessageAudio(message.id, signal))
  const on = state === 'playing' || state === 'loading'
  return (
    <IconButton
      icon={on ? 'pause' : 'play'}
      label={on ? 'Pause' : state === 'failed' ? 'Could not play here. Try again' : `Listen here to ${message.name}`}
      className={state === 'failed' ? 'plain error' : 'plain'}
      onClick={toggle}
    />
  )
}
