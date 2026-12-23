import { describeHours, hourName, type Hour } from '../lib/day'

const TICKS = [0, 6, 12, 18]

export function HourChart({ hours }: { hours: Hour[] }) {
  const most = Math.max(1, ...hours.map(hour => hour.events))
  const total = hours.reduce((sum, hour) => sum + hour.events, 0)
  const people = hours.some(hour => hour.person)

  return (
    <figure className="hours">
      <div role="img" aria-label={`Events per hour. ${describeHours(hours)}`}>
        <div className="bars">
          {hours.map((hour, index) => (
            <div
              key={index}
              data-testid="hour"
              className={hour.person ? 'bar person' : 'bar'}
              title={hour.events > 0 ? `${hourName(index)}: ${hour.events}` : undefined}
              style={{ height: hour.events > 0 ? `max(4px, ${(hour.events / most) * 100}%)` : 0 }}
            />
          ))}
        </div>
        <div className="ticks">
          {TICKS.map(hour => (
            <span key={hour}>{new Date(2000, 0, 1, hour).toLocaleTimeString(undefined, { hour: 'numeric' })}</span>
          ))}
        </div>
      </div>
      <figcaption className="muted" aria-hidden="true">
        {total === 0 ? 'No activity' : `${total} ${total === 1 ? 'event' : 'events'}`}
        {people && '. Green hours had a person.'}
      </figcaption>
    </figure>
  )
}
