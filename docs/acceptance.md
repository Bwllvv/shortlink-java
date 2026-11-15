# Соответствие критериям и проверка перед сдачей

Это карта реализации и тестов, а не обещание оценки ментора.

| Критерий | Реализация | Проверка |
| --- | --- | --- |
| Алгоритм и уникальность | SecureRandom, глобальная история кодов, повтор при коллизии | LinkServiceTest: sameUrl…, retriesCodeCollision, neverReusesDeletedCode |
| Переход из консоли | open → атомарный visit → Browser | HttpCliTest: fullCliLifecycleWithBrowserAndOwnerAdministration |
| Лимит | Проверка + инкремент в одной транзакции | concurrentVisitorsCannotBypassLimit: 100 запросов, ровно 10 успешных |
| TTL и автоудаление | Фоновый worker + проверка при операции + очистка после простоя | expiresAtExactBoundary…, backgroundWorkerDeletesWithoutRequests, expiredOfflineLinks… |
| UUID и права | UUID v4 bearer, проверка owner в core | cannotEditOrDeleteAnotherUsersLink, apiCannotEditOrDeleteForeignLink… |
| Конфигурация | config.properties, строгая валидация | loadsAllConfig…, rejectsUnknownConfigKey… |
| Несколько пользователей/ссылок | Отдельные профили, фильтрация по UUID | oneUserCanHaveSeveralLinks…, twoCliProfiles… |
| Уведомления | Сохранённые notices, вывод CLI и TTL-лог | lastAllowedVisit…, noticesAreOwnerOnlyAndBounded, expiryProduces410… |
| Администрирование | edit: URL, TTL, общий лимит; delete | ownerCanChangeUrlLimitAndTtl, cannotLowerLimit… |
| Устойчивость | Проверка входа, атомарный файл, откат, системная блокировка | invalidUrls…, corruptDatabase…, failedDiskCommit…, malformedInputs… |
| UX | help, примеры, явные ошибки и no-browser | helpDoesNotNeedServerOrConfig, unknownCommand…, browserFailure… |
| Unit + интеграционные тесты | JUnit 5, более 50 сценариев | mvn verify, target/surefire-reports |
| Архитектура | core / infra / ui, Repository + Clock + generators через DI | docs/architecture.md |
| Документация | Установка, команды, конфигурация, API, модули, тесты | README.md и docs/ |
| Автоматизация | Java CI, Maven verify, Spotless, compiler lint, .editorconfig | .github/workflows/ci-cd.yml |

Перед отправкой ссылки:

1. Выполнить `mvn verify` и проверить отсутствие ошибок.
2. Запустить `serve`, создать двух пользователей и несколько ссылок.
3. Проверить открытие ссылки с лимитом 1: первый переход разрешён,
   второй заблокирован; чужой профиль не может редактировать ссылку.
4. Создать ссылку с `--ttl PT2S`, подождать истечения и проверить
   `notifications` и исчезновение ссылки из `list`.
5. Перезапустить сервер и убедиться, что неистёкшие ссылки сохранились.
6. Дождаться зелёного CI на GitHub, проверить открытый доступ к репозиторию.
7. Отправить ссылку на корень отдельного репозитория через форму сдачи.
