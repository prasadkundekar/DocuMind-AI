import type { ComponentProps } from 'react'
import { cn } from '@/lib/utils'

interface AlertProps extends ComponentProps<'div'> {
  variant?: 'error' | 'success'
}

export function Alert({ className, variant = 'error', ...props }: AlertProps) {
  return (
    <div
      role="alert"
      className={cn(
        'flex items-start gap-2.5 rounded-lg border px-3.5 py-3 text-sm',
        variant === 'error'
          ? 'border-down/30 bg-down-surface text-down'
          : 'border-up/30 bg-up-surface text-up',
        className,
      )}
      {...props}
    />
  )
}

