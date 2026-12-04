import {
  Select,
  SelectContent,
  SelectGroup,
  SelectItem,
  SelectLabel,
  SelectTrigger,
  SelectValue,
} from '@/components/ui/select'
import { cn } from '@/lib/utils'

type Option = { value: string; label: string }

type Choices =
  | { options: Option[]; groups?: never }
  | { groups: { label: string; options: Option[] }[]; options?: never }

export function FilterSelect({ ariaLabel, value, onChange, allLabel, className, disabled, ...choices }: {
  ariaLabel: string
  /** 空字串＝未篩選（全部）。 */
  value: string
  onChange: (value: string) => void
  /** 「全部」首項之顯示文字，如「全部狀態」；不給＝必選其一（無「全部」項）。 */
  allLabel?: string
  className?: string
  disabled?: boolean
} & Choices) {
  const item = (option: Option) => <SelectItem key={option.value} value={option.value}>{option.label}</SelectItem>
  const all = allLabel !== undefined && <SelectItem value="all">{allLabel}</SelectItem>
  return (
    <Select value={value || (allLabel === undefined ? undefined : 'all')} onValueChange={(next) => onChange(next === 'all' ? '' : next)} disabled={disabled}>
      <SelectTrigger aria-label={ariaLabel} className={cn('bg-card data-[size=default]:h-9', className)}>
        <SelectValue />
      </SelectTrigger>
      <SelectContent>
        {choices.groups ? (
          <>
            {/* 「全部」也包一層，與各段的選項對齊 */}
            {all && <SelectGroup>{all}</SelectGroup>}
            {choices.groups.map((group) => (
              <SelectGroup key={group.label}>
                <SelectLabel>{group.label}</SelectLabel>
                {group.options.map(item)}
              </SelectGroup>
            ))}
          </>
        ) : (
          <>
            {all}
            {choices.options.map(item)}
          </>
        )}
      </SelectContent>
    </Select>
  )
}
