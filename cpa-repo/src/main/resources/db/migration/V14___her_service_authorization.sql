CREATE TABLE her_service_authorization
(
    her_id      BIGINT PRIMARY KEY CHECK (her_id > 0),
    revision    BIGINT NOT NULL CHECK (revision > 0),
    modified_at TIMESTAMP NOT NULL
);

CREATE TABLE her_service_grant
(
    her_id  BIGINT NOT NULL REFERENCES her_service_authorization (her_id),
    service TEXT NOT NULL CHECK (btrim(service) <> ''),
    PRIMARY KEY (her_id, service)
);

CREATE TABLE her_service_authorization_history
(
    her_id            BIGINT NOT NULL REFERENCES her_service_authorization (her_id),
    revision          BIGINT NOT NULL CHECK (revision > 0),
    previous_services TEXT NOT NULL,
    services          TEXT NOT NULL,
    actor             TEXT NOT NULL CHECK (btrim(actor) <> ''),
    modified_at       TIMESTAMP NOT NULL,
    source            VARCHAR(16) NOT NULL CHECK (source IN ('MANUAL', 'CPA_IMPORT')),
    source_cpa_ids    TEXT NOT NULL,
    PRIMARY KEY (her_id, revision)
);
