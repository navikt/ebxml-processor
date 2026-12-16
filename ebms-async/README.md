# ebms-async

Håndterer asynkron ebXML-meldingstrafikk via Kafka. Konsumerer meldinger fra smtp-transport, behandler dem gjennom samme kjede som ebms-provider (CPA-validering → ebms-payload → ebms-send-in), og produserer kvitteringer og signaler tilbake på Kafka.

## API

| Metode | Endepunkt | Beskrivelse |
|---|---|---|
| `GET` | `/api/payloads/{referenceId}` | Hent lagrede payloads for en referanse-ID (krever Azure AD-autentisering) |
| `GET` | `/api/messages/pending-ack` | Hent meldinger som mangler acknowledgements|
| `GET` | `/api/messages/pending-ack/view` | HTML-visning av meldinger som mangler acknowledgements|
| `GET` | `/api/unacknowledge/{messageId}` | Angir en melding som ikke-aknowledged|
| `GET` | `/api/retry/incoming/limit/{retryLimit}` | Kjør retry-kø for innkommende meldinger manuelt med angitt grense |
| `GET` | `/api/retry/outgoing/limit/{retryLimit}` | Kjør retry-kø for utgående meldinger manuelt med angitt grense |
| `GET` | `/api/retry/incoming/rerun/offset/{offset}` | Rekjør en spesifikk melding fra retry-kø for innkommende meldinger |
| `GET` | `/api/retry/incoming/rerun/offset/{offset}` | Rekjør en spesifikk melding fra retry-kø for utgående meldinger |
| `GET` | `/api/retry/outgoing/rerun/interval/` | Rekjører utgående retry-meldinger mellom offset angitt ved parameterene start og end |
| `GET` | `/api/redeliver/offset/{offset}` | TODO |
| `GET` | `/api/retry/incoming/force/offset/{offset}` | Plasserer melding fra innkommende payload-kø (angitt ved offset) til innkommende retry-kø|
| `GET` | `/api/retry/outgoing/force/offset/{offset}` | Plasserer melding fra utgående payload-kø (angitt ved offset) til utgående retry-kø|
| `GET` | `/api/pauseretry` | Sett automatisk retry på pause |
| `GET` | `/api/resumeretry` | Gjenoppta automatisk retry |
| `POST` | `/api/retry/incoming/skip` | Tar imot en liste av requestId'er som skal skippes - disse lagres i database|
| `GET` | `/internal/health/liveness` | Liveness-sjekk |
| `GET` | `/internal/health/readiness` | Readiness-sjekk |
| `GET` | `/prometheus` | Prometheus-metrikker |

### Autentiserte endepunkter

Følgende to endepunkter krever machine-to-machine token (`idtyp=app`) med angitte rolle:

| Endepunkt | Påkrevd rolle | Tildelte konsumenter |
| --- | --- | --- |
| `GET /api/payloads/{referenceId}` | `payload.read` | `smtp-transport` |
| `POST /api/retry/incoming/skip` | `retry.skip` | `emottak-monitor` |

## Kafka

Konsumerer to topics og produserer til to topics, konfigurert via `ebms_kafka_queues.conf`:

| Topic | Retning | Beskrivelse |
|---|---|---|
| `team-emottak.smtp.in.ebxml.payload` | inn | Fagmeldinger fra smtp-transport |
| `team-emottak.smtp.in.ebxml.signal` | inn | Signalmeldinger (kvitteringer m.m.) fra smtp-transport |
| `team-emottak.smtp.out.ebxml.payload` | ut | Utgående fagmeldingssvar |
| `team-emottak.smtp.out.ebxml.signal` | ut | Kvitteringer (Acknowledgment) og feilmeldinger (MessageError) |

## Utgående svar over HTTP

Når mottakerens DeliveryChannel i CPA-en bruker HTTP, sender ebms-async svaret direkte til HTTP-endepunktet i CPA-en, ikke til `team-emottak.smtp.out.ebxml.payload`. Kallet går gjennom webproxy.

Mottakeren skal svare synkront med en ebXML-melding:

- Acknowledgment: meldingen regnes som levert og venter ikke lenger på kvittering. Resend-jobben sender den ikke på nytt.
- MessageError: ebms-async prøver på nytt via retry-køen.
- En annen status enn 2xx, eller 2xx uten en ebXML-melding vi kjenner igjen: ebms-async prøver på nytt via retry-køen.

## Database

Bruker PostgreSQL for mellomlagring av payloads og sporing av meldinger som venter på kvittering. Skjemamigrering håndteres av Flyway.
