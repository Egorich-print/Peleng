# STATUS — Peleng

## 2026-12-02 — основание проекта, исследование возможностей

**Сделано**

- Создан проект `Peleng` в `/Volumes/Netac_SSD/ai-workstation/Projects`.
- Написано исследование по направлениям: позиционирование, защита от спуфинга,
  карты 2.5D, транспорт и расписания, энергия и фон, приватность, стэк.
- Реализован и протестирован гейт правдоподобия позиции:
  `spike/trust-engine`, Rust 1.100 / edition 2024, 10 тестов, все зелёные.
- Визуальный язык снят с BTP (токены v2) и переопределён под навигацию:
  `docs/design/VISUAL-STYLE.md`.
- Записаны решения: `docs/adr/ADR-001…007`.
- Записан prior art и выбрана лицензия: `docs/research/09-prior-art.md`,
  `docs/adr/ADR-007-license.md`, `LICENSE` (AGPL-3.0-only),
  `THIRD-PARTY-NOTICES.md`.

**Проверено измерением**

- `cargo test` в `spike/trust-engine`: 10 passed, 0 failed (2026-12-02).
- `rustc 1.100.0`, `cargo 1.100.0`.

**Не проверено**

- Ни одна Android-сборка не сделана: ни MapLibre, ни GPUI, ни оболочка.
- Точность PDR и Wi-Fi/BLE — по литературе, не по полевому треку.
- Энергопрофиль — оценка, не замер.
- Доступность GTFS по маршруткам и электричкам — частично.

## Артефакты графа

- `graphify-out/graph.html` — интерактивный граф: 127 узлов, 280 рёбер,
  11 сообществ.
- `graphify-out/GRAPH_REPORT.md` — отчёт: god nodes, неожиданные связи,
  пробелы.
- `graphify-out/graph.json` — машинный граф для запросов и MCP.
- Граф построен до добавления §09 и ADR-007; для обновления — `graphify --update`.

## Не сделано по инфраструктуре

- Проект не внесён в `PROJECTS.md` и `.index/cards.json`: нужен
  `Tools/project-scaffold.py --apply --only Peleng`, затем
  `Tools/workspace-map.py`.
- Git-репозиторий не инициализирован, коммитов нет.

**Следующий шаг**

M0: пять спайков (S1–S5) из `docs/research/00-synthesis.md`. Первый — S2
(GPUI-Android), потому что от него зависит выбор оболочки и сроки.
