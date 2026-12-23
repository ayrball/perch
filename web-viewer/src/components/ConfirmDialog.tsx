import { useId } from 'react'
import { createPortal } from 'react-dom'
import { useDialog } from '../hooks/useDialog'

interface ConfirmDialogProps {
  title: string
  text: string
  confirm: string
  onConfirm: () => void
  onCancel: () => void
}

/** Outside the page's own tree, because the controls it is opened from can fade away. */
export function ConfirmDialog({ title, text, confirm, onConfirm, onCancel }: ConfirmDialogProps) {
  const id = useId()
  const dialog = useDialog<HTMLDivElement>(onCancel)
  return createPortal(
    <div className="scrim">
      <div
        {...dialog}
        role="alertdialog"
        aria-modal="true"
        aria-labelledby={`${id}-title`}
        aria-describedby={`${id}-text`}
        className="confirm"
      >
        <h2 id={`${id}-title`}>{title}</h2>
        <p id={`${id}-text`} className="muted">
          {text}
        </p>
        <div className="button-row end">
          <button className="button" onClick={onCancel}>
            Cancel
          </button>
          <button className="button primary" onClick={onConfirm}>
            {confirm}
          </button>
        </div>
      </div>
    </div>,
    document.body,
  )
}
