# cpa-repo

Lagrer og validerer CPAer (Collaboration Protocol Agreements). Validerer innkommende og utgående meldinger mot relevant CPA og returnerer prosesseringskonfigurasjon til ebms-provider og ebms-async.

## API

| Metode | Endepunkt | Beskrivelse |
|---|---|---|
| `POST` | `/cpa` | Legg til en ny CPA |
| `GET` | `/cpa/{cpaId}` | Hent en CPA |
| `DELETE` | `/cpa/delete/{cpaId}` | Slett en CPA |
| `POST` | `/cpa/validate/{requestId}` | Valider en melding mot relevant CPA |
| `POST` | `/cpa/messagingCharacteristics` | Hent meldingskarakteristikker for en CPA |
| `GET` | `/cpa/timestamps/last_updated` | Hent tidsstempler for sist oppdaterte CPAer |
| `GET` | `/cpa/timestamps/last_updated/latest` | Hent siste oppdateringstidspunkt |
| `GET` | `/cpa/timestamps/last_used` | Hent tidsstempler for sist brukte CPAer |
| `GET` | `/cpa/{cpaId}/party/{partyType}/{partyId}/encryption/certificate` | Hent krypteringssertifikat for en part |
| `POST` | `/signing/certificate` | Hent signeringssertifikat |
| `GET` | `/cpa/partnerId/{herId}` | Hent partner-ID for et HER-ID |
| `GET` | `/partner/her/{herId}` | Hent partnerinformasjon for et HER-ID |
| `GET` | `/internal/health/liveness` | Liveness-sjekk |
| `GET` | `/internal/health/readiness` | Readiness-sjekk |
| `GET` | `/prometheus` | Prometheus-metrikker |

## Meldingsvalidering

Ved meldingsvalidering sjekkes service og action per retning mot `src/main/resources/roles/valid-roles.yaml` før oppslag i CPA eller Adresseregisteret. Kombinasjoner som ikke er tillatt, avvises med `recoverable = false` og skal ikke forsøkes på nytt. Gyldige ebMS-signaler (`Acknowledgment` og `MessageError`) er unntatt. Roller inngår ikke i denne forhåndssjekken; eksisterende rollevalidering og rolleoppslag er uendret.

## Database

Bruker Oracle (legacy, via Vault) og PostgreSQL. Skjemamigrering håndteres av Flyway.

### Tjenestetilganger per HER

`HerServiceAuthorizationRepository` lagrer varige tjenestetilganger i PostgreSQL,
uavhengig av CPA-er og Adresseregisteret-cachen. Denne lagringen er foreløpig ikke
koblet til meldingsvalidering eller administrative endepunkter.

En oppdatering erstatter hele tjenestesettet og krever forventet revisjon.
`expectedRevision = null` oppretter kun nye HER-oppføringer; en eksisterende
oppføring gir revisjonskonflikt. Et tomt tjenestesett beholdes som en eksplisitt
tilbakekalling, slik at senere CPA-import ikke kan gjenopprette tilgangene.
CPA-import krever kilde-CPA-ID-er og kan kun opprette nye oppføringer.

Tilganger, revisjon og endringshistorikk lagres i samme transaksjon. Historikken
inneholder tidligere og nye tjenester, aktør, tidspunkt og kilde. Kalleren må
levere en betrodd aktøridentifikator, aldri et tilgangstoken.

`ValidRoles.services` gir en sortert liste over unike forretningstjenester fra
`valid-roles.yaml`. `HerServiceAuthorizationService` kontrollerer tjenestetilgang
for avsenders HER ved innkommende meldinger og mottakers HER ved utgående meldinger.
Kontrollen beholder eksisterende service/action- og innkommende rollekontroller;
utgående roller utledes fortsatt fra katalogen av den eksisterende AR-flyten.
Partneren må ha nøyaktig én HER-ID med en positiv numerisk verdi.

Manglende tilgang gir en recoverable `DELIVERY_FAILURE` slik at meldingen kan
forsøkes på nytt etter at tilgang er gitt. Gyldige `Acknowledgment`- og
`MessageError`-signaler er unntatt tjenestetilgangskontrollen. Databasefeil
propageres, og tolkes ikke som manglende tilgang. Autorisasjonstjenesten er
foreløpig ikke koblet til AR-validering; dette og autentiserte administrative
endepunkter legges til i senere steg.
