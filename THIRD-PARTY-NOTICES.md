# Third-party notices — Peleng

> Обновлено: 2026-12-04, по фактически собранному APK 0.6.0 и пакету v5.
> Peleng распространяется под AGPL-3.0-only (см. LICENSE). Компоненты ниже
> сохраняют свои лицензии; их условия применяются к соответствующим частям.

## Включено в APK

| Компонент | Версия | SPDX | Что используется |
|---|---|---|---|
| MapLibre Native Android | 13.8.0 | BSD-2-Clause | рендер карты, PMTiles, asset-глифы |
| AndroidX / Jetpack Compose | BOM 2026.06.00 | Apache-2.0 | UI, жизненный цикл, Activity Result |
| Kotlin stdlib | 2.2.10 | Apache-2.0 | язык и рантайм |
| jni (Rust crate) | 0.21.1 | MIT OR Apache-2.0 | мост Kotlin ↔ Rust |
| Noto Sans (glyph PBF) | fonts v2.0 | OFL-1.1 | подписи на карте |

## Включено в пакет данных (не в APK)

| Компонент | Версия | SPDX | Что используется |
|---|---|---|---|
| OpenStreetMap data | 2026-12-02 | ODbL 1.0 | улицы, здания, точки, адреса; places.db schema 2, walk.bin PLGR0002 |
| pmtiles (формат) | v3 | BSD-3-Clause | контейнер тайлов (формат, не код) |

## Инструменты сборки (не распространяются)

| Компонент | Версия | SPDX | Что делает |
|---|---|---|---|
| Planetiler | 0.11.1 | Apache-2.0 | OSM PBF → PMTiles |
| osmpbf (Rust crate) | 0.3.8 | MIT | разбор OSM PBF |
| rusqlite (Rust crate) | 0.40.2 | MIT | сборка places.db |
| SQLite (bundled) | 3.51.x | Public Domain | FTS4-индекс (только при сборке) |
| Noto Sans fonts zip | v2.0 | OFL-1.1 | источник глифов |
| JUnit | 4.13.2 | EPL-1.0 | JVM-тесты нормализации и ранжирования; в APK не входит |

## Данные

| Данные | Лицензия | Условие |
|---|---|---|
| OpenStreetMap | ODbL 1.0 | атрибуция «© OpenStreetMap contributors», share-alike на производную базу |
| beaconDB | public domain | не используется в этой сборке |
| GTFS-фиды | по лицензии публикатора | не входят в MVP |

## Запрещено включать

- Ассеты OsmAnd (CC-BY-NC-ND).
- Код Flock-You (нет лицензии).
- Проприетарные SDK, аналитику и карты Яндекс/2ГИС/Google.
- GMS / Fused Location Provider в критическом пути.

## Как поддерживать

1. Новый компонент — строка в таблице и, если требуется, файл в LICENSES/.
2. Для Apache-2.0 сохранять NOTICE компонента.
3. Для BSD/MIT сохранять текст копирайта.
4. Проверять список на каждом релизе.
