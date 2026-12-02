# Graph Report - Peleng  (2026-12-02)

## Corpus Check
- Corpus is ~14,930 words - fits in a single context window. You may not need a graph.

## Summary
- 157 nodes · 337 edges · 12 communities (10 shown, 2 thin omitted)
- Extraction: 99% EXTRACTED · 1% INFERRED · 0% AMBIGUOUS · INFERRED: 4 edges (avg confidence: 0.85)
- Token cost: 0 input · 0 output

## Community Hubs (Navigation)
- Ядро гейта: тесты и конфиг
- Типы и API гейта
- Открытые проекты: prior art
- Проект, ADR и лицензия
- Карты, данные, приватность
- Стэк и оболочка
- Визуальный слой и фон
- Позиционирование без GPS
- Защита от спуфинга
- Транспорт и расписания
- Шаблон ADR
- Крейт peleng-trust

## God Nodes (most connected - your core abstractions)
1. `Похожие открытые проекты и что брать` - 27 edges
2. `Prior art: открытые проекты` - 23 edges
3. `TrustEngine` - 17 edges
4. `walk()` - 13 edges
5. `Синтез: вердикт и план` - 12 edges
6. `fix()` - 11 edges
7. `TrustState` - 10 edges
8. `Глушение и спуфинг: защита` - 10 edges
9. `Гейт правдоподобия позиции` - 10 edges
10. `Outcome` - 9 edges

## Surprising Connections (you probably didn't know these)
- `TrustState` --implements--> `Машина состояний доверия`  [EXTRACTED]
  spike/trust-engine/src/lib.rs → docs/research/02-spoofing-defense.md
- `Глушение и спуфинг: защита` --references--> `TrustEngine`  [EXTRACTED]
  docs/research/02-spoofing-defense.md → spike/trust-engine/src/lib.rs
- `TrustEngine` --implements--> `Гейт правдоподобия позиции`  [EXTRACTED]
  spike/trust-engine/src/lib.rs → docs/research/02-spoofing-defense.md
- `AGENTS.md — контракт Peleng` --references--> `Похожие открытые проекты и что брать`  [EXTRACTED]
  AGENTS.md → docs/research/09-prior-art.md
- `STATUS — Peleng` --references--> `Похожие открытые проекты и что брать`  [EXTRACTED]
  STATUS.md → docs/research/09-prior-art.md

## Import Cycles
- None detected.

## Hyperedges (group relationships)
- **Оффлайн-позиционирование** — docs_research_01_positioning_gnss, docs_research_01_positioning_pdr, docs_research_01_positioning_wifi_rtt, docs_research_01_positioning_ble_anchors, docs_research_01_positioning_ekf [EXTRACTED 1.00]
- **Транспортный конвейер** — docs_research_04_transit_routing_gtfs, docs_research_04_transit_routing_moscow_feed, docs_research_04_transit_routing_raptor, docs_research_04_transit_routing_three_profiles, docs_research_04_transit_routing_fares [EXTRACTED 1.00]
- **Приватная архитектура** — docs_research_06_privacy_threat_model_no_gms, docs_research_06_privacy_threat_model_supl, docs_research_06_privacy_threat_model_network_profile, docs_research_00_synthesis_data_packages [EXTRACTED 1.00]
- **Лицензионный контур** — docs_adr_adr_007_license_agpl, docs_research_09_prior_art_license_compatibility, docs_adr_adr_007_license_one_license_boundary, third_party_notices [EXTRACTED 1.00]

## Communities (12 total, 2 thin omitted)

### Community 0 - "Ядро гейта: тесты и конфиг"
Cohesion: 0.21
Nodes (23): a_persistent_new_position_needs_a_minute(), a_real_drive_is_not_rejected(), accepts_normal_walk(), DEG, duplicate_timestamp_is_stale(), EARTH_R_M, fix(), GateConfig (+15 more)

### Community 1 - "Типы и API гейта"
Cohesion: 0.14
Nodes (16): Candidate, Estimate, Fix, local_delta(), Outcome, RejectReason, Jump, Mock (+8 more)

### Community 2 - "Открытые проекты: prior art"
Cohesion: 0.19
Nodes (20): Похожие открытые проекты и что брать, BRouter, CoMaps, Flock-You, GNSSAlarm, GraphHopper, MockLocationDetector, MonTransit (+12 more)

### Community 3 - "Проект, ADR и лицензия"
Cohesion: 0.19
Nodes (13): AGENTS.md — контракт Peleng, ADR-001 — границы проекта, ADR-007 — лицензия AGPL-3.0-only, Журнал основания 2026-12-02, Карта документации Peleng, Синтез: вердикт и план, Матрица выполнимости, Спайки M0 (+5 more)

### Community 4 - "Карты, данные, приватность"
Cohesion: 0.20
Nodes (10): ADR-004 — рендерер карты, ADR-006 — приватность, Пакеты данных по регионам, Карты OSM и 2.5D, 2.5D через fill-extrusion, Оффлайн-поиск SQLite FTS5, MapLibre Native Android, Конвейер planetiler/tilemaker (+2 more)

### Community 5 - "Стэк и оболочка"
Cohesion: 0.31
Nodes (8): ADR-002 — оболочка и гейт GPUI, Выбор стэка: Rust и GPUI, Kotlin/Compose оболочка, egui/eframe, gpui-mobile, Карта как нативная Surface, Открытые вопросы, Гейт S2 (GPUI)

### Community 6 - "Визуальный слой и фон"
Cohesion: 0.33
Nodes (8): Визуальный язык Peleng, Палитра карты, Уведомление-компас, Токены BTP v2, Энергия и фон, Foreground service (location), Бюджет энергии, Уведомление-компас RemoteViews

### Community 7 - "Позиционирование без GPS"
Cohesion: 0.40
Nodes (9): Позиционирование без GPS, BLE-якоря, EKF-слияние источников, GNSS, Pedestrian dead reckoning, Сенсорный батчинг, Wi-Fi отпечатки, Wi-Fi RTT (802.11mc) (+1 more)

### Community 8 - "Защита от спуфинга"
Cohesion: 0.42
Nodes (7): ADR-003 — гейт доверия к позиции, Глушение и спуфинг: защита, Детекторы C/N0 и AGC, Геозоны известных аномалий, Состояние HOLD, Машина состояний доверия, Гейт правдоподобия позиции

### Community 9 - "Транспорт и расписания"
Cohesion: 0.39
Nodes (6): ADR-005 — транспортный движок, Транспорт и расписания, Тарифная модель, GTFS, Московский GTFS-фид mdb-3226, RAPTOR/CSA

## Knowledge Gaps
- **14 isolated node(s):** `peleng-trust`, `Lost`, `Hold`, `DeadReckoning`, `Degraded` (+9 more)
  These have ≤1 connection - possible missing edges or undocumented components. (Counts symbols only; 23 node(s) total have ≤1 connection when file, concept and rationale nodes are included.)
- **2 thin communities (<3 nodes) omitted from report** — run `graphify query` to explore isolated nodes.

## Suggested Questions
_Questions this graph is uniquely positioned to answer:_

- **Why does `TrustEngine` connect `Типы и API гейта` to `Защита от спуфинга`, `Ядро гейта: тесты и конфиг`?**
  _High betweenness centrality (0.410) - this node is a cross-community bridge._
- **What connects `peleng-trust`, `Lost`, `Hold` to the rest of the system?**
  _14 weakly-connected nodes found - possible documentation gaps or missing edges._
- **Should `Типы и API гейта` be split into smaller, more focused modules?**
  _Cohesion score 0.1383399209486166 - nodes in this community are weakly interconnected._
- **Why does `Гейт правдоподобия позиции` connect `Защита от спуфинга` to `Типы и API гейта`, `Открытые проекты: prior art`, `Проект, ADR и лицензия`, `Позиционирование без GPS`?**
  _High betweenness centrality (0.280) - this node is a cross-community bridge._
- **Why does `Синтез: вердикт и план` connect `Проект, ADR и лицензия` to `Защита от спуфинга`, `Открытые проекты: prior art`, `Карты, данные, приватность`?**
  _High betweenness centrality (0.271) - this node is a cross-community bridge._