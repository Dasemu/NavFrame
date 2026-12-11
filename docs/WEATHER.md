# Pre-ride weather warning

When a route is prepared (calculated or imported), NavFrame checks the forecast along it and shows
one line under the route summary, before the rider presses Start:

- `⚠ Tiempo en la ruta: lluvia hacia el km 12 (desde las 11:00) · niebla hacia el km 5 (ahora).`
- `Tiempo en la ruta: sin avisos de lluvia, niebla, viento ni frío.`
- `Tiempo en la ruta: previsión no disponible.` (offline, timeout or bad response)

The check never blocks routing or guidance, and it is not repeated on reroutes. Simulated routes
are not checked. It can be switched off in Settings → "Aviso de tiempo en la ruta" (on by default,
preference `navigation_alerts/route_weather_enabled`).

## Provider

[Open-Meteo](https://open-meteo.com/) `/v1/forecast`: worldwide coverage, no API key, data under
CC BY 4.0 (credited in Settings). The free tier is for non-commercial use with daily request
limits; a public or commercial release needs an Open-Meteo plan or another provider. National
warning services (for example AEMET in Spain) are not used: they need keys and only cover one
country.

## What leaves the phone

One GET per prepared route, from `core/RouteWeather.kt`:

- At most 6 points, one per ~15 km, evenly spaced and never at the route's ends (the first and last
  points sit half a spacing in from the origin and destination).
- Each point is snapped to a 0.05° grid (about 5 km); points in the same cell are sent once.
- Only the hourly variables needed and only the hours the ride needs (`forecast_hours` ≤ 48).
- No identifiers or cookies, a generic `User-Agent`, and nothing is stored or cached.

Open-Meteo still sees the phone's IP address and a coarse outline of the route, which is the
trade-off of using an online forecast.

## Hazards

Each point is checked from shortly after departure until 30 minutes after the router's expected
passage time (router times often run long, see [Routing](ROUTING.md)). For each hazard the first
point along the route where it appears is reported, most severe first:

| Hazard | Trigger |
| --- | --- |
| tormenta | WMO code 95–99 |
| nieve o hielo | WMO code 71–77, 85–86, freezing drizzle/rain 56, 57, 66, 67 |
| lluvia fuerte | precipitation ≥ 4 mm/h, or code 65/82 with probability ≥ 50 % |
| lluvia | precipitation ≥ 0.3 mm/h, or a drizzle/rain/shower code with probability ≥ 50 % |
| niebla | WMO code 45/48, or visibility < 1 000 m |
| rachas fuertes | gusts ≥ 60 km/h |
| frío, posible hielo | temperature ≤ 3 °C |

This is guidance from a model forecast, not an official warning.
