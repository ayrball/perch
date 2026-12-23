import { describeHours, hourName, type Hour } from '../lib/day'

const TICKS = [0, 6, 12, 18]

/** One bar for each hour. The green part of a bar had a person. */
export function HourChart({ hours }: { hours: Hour[] }) {
  const most = Math.max(1, ...hours.map(hour => hour.events))
  const total = hours.reduce((sum, hour) => sum + hour.events, 0)
  const people = hours.reduce((sum, hour) => sum + hour.people, 0)

  return (
    <figure className="hours">
      <div role="img" aria-label={`Events per hour. ${describeHours(hours)}`}>
        <div className="bars">
          {hours.map((hour, index) => (
            <div
              key={index}
              data-testid="hour"
              className={hour.people > 0 ? 'bar person' : 'bar'}
              title={hour.events > 0 ? `${hourName(index)}: ${hour.events}` : undefined}
              style={{ height: hour.events > 0 ? `max(5px, ${(hour.events / most) * 100}%)` : 0 }}
            >
              {hour.people > 0 && <span style={{ height: `max(5px, ${(hour.people / hour.events) * 100}%)` }} />}
            </div>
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
        {people > 0 && (
          <span className="legend">
            <span className="swatch" />
            {people} with a person
          </span>
        )}
      </figcaption>
    </figure>
  )
}
