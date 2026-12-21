CREATE TABLE skip_retry
(
    request_id       UUID              NOT NULL PRIMARY KEY,
    saved_at         TIMESTAMP         NOT NULL DEFAULT now()
);
