import type { ButtonHTMLAttributes, Ref } from 'react'
import { Icon, type IconName } from './Icon'

interface IconButtonProps extends ButtonHTMLAttributes<HTMLButtonElement> {
  icon: IconName
  /** The spoken name, also shown when the mouse rests on it. */
  label: string
  ref?: Ref<HTMLButtonElement>
}

/** A round button with only a picture on it. */
export function IconButton({ icon, label, className = '', ...rest }: IconButtonProps) {
  return (
    <button type="button" {...rest} className={`round ${className}`} aria-label={label} title={label}>
      <Icon name={icon} size={22} />
    </button>
  )
}
