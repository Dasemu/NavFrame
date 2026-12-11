# Fuel stations

The **⛽** button on the map (also **☰ → Gasolineras**) lists fuel stations near the rider: the fresh GPS position, otherwise the map centre. One tap on a row calculates the route there; **+** adds the station as an intermediate stop. The phone map shows the listed stations as markers.

Choices, remembered between uses: fuel (**Gasolina 95**, **Gasolina 98**, **Diésel**), sort (**Más baratas**, the default, or **Más cercanas**) and **Abiertas** (on by default). The list covers 10 km and widens to 25 km when fewer than three stations match. Distances are straight-line, not road distance.

The search runs only when the sheet is opened or a fuel chip is tapped. It needs Internet; offline, **☰ → Lugares cercanos → Gasolina** still lists stations from installed regional catalogs, without prices or open status.

## Sources

| Area | Source | Prices | Open now | Notes |
|---|---|---|---|---|
| Spain (mainland, Balearics, Canaries) | Ministerio para la Transición Ecológica, `EstacionesTerrestres/FiltroProducto/{id}` | Yes | From the published weekly hours | Whole country, one download per fuel (a few MB, gzip), cached 30 min in the app cache. Up to 24 h old data is used when the service is down, with a note. Restricted-sale stations (`Tipo Venta` R, members only) are hidden. |
| France | data.economie.gouv.fr, `prix-des-carburants-en-france-flux-instantane-v2` (Licence Ouverte 2.0) | Yes (95 falls back to E10) | Only "24/24" automats; other hours unknown | 20 km radius query. The dataset has no brand, so the address is the name. |
| Austria | E-Control Spritpreisrechner, `search/gas-stations/by-address` | Yes (Super 95 / Diesel) | Live flag | Returns the cheapest few stations nearby. |
| Germany | Tankerkönig (MTS-K data, CC BY 4.0), `list.php` | Yes (E5 / Diesel) | Live flag | Needs the rider's own free key from tankerkoenig.de: **Ajustes → Servidores** → *Clave Tankerkönig*. Without it the app shows OSM stations and says so. |
| Everywhere else, or when the above return nothing nearby or fail | OpenStreetMap through Overpass (`amenity=fuel`, 25 km) | No | From `opening_hours` (common subset) | Sorted by distance when no prices exist. Stations tagged as lacking the fuel or `access=private/no` are hidden. |

Coverage is decided by rough bounding boxes; near a border several official sources may be asked and their results merged. If none returns stations within 30 km the app falls back to OSM.

Not yet included (candidates): Italy (MIMIT daily CSV files), Portugal (DGEG), United Kingdom (statutory Fuel Finder feed, needs registration), Australia/New Zealand state feeds, and other national open-data services.

## Open status

- Spain: `Horario` such as `L-D: 24H` or `L-V: 07:00-22:00; S: 08:00-14:00`, including split shifts (`y`) and overnight ranges. Days not listed are closed.
- OSM: `24/7`, weekday ranges and lists, `off`, bare time ranges. Public/school holiday rules are ignored.
- Any format the parser does not fully understand is shown as *Horario no disponible*; such stations stay in the list after the open ones instead of being hidden. Holidays are never taken into account.

## Low-cost label

Stations whose brand is a known unattended or hypermarket chain (Plenoil, Ballenoil, Petroprix, Easygas, Alcampo, Carrefour, E.Leclerc, …) show *low-cost*. It is a hint only: sorting uses the published price, and the label breaks ties.

## Code

- `core/.../FuelStations.kt`: models, parsers for every source, schedule evaluation and selection/sorting (unit tested in `FuelStationsTest`).
- `app/.../FuelStationFinder.kt`: HTTP, source choice, Spain cache and fallbacks (`FuelStationFinderTest`).
- `MainActivity.showFuelStations()`: the sheet (`MainActivityFuelTest`, preview `app/build/outputs/preview/fuel-stations-sheet.png`).
