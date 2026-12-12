-- Existing installations may already have either table from Hibernate.
CREATE TABLE IF NOT EXISTS roles (
    value varchar(255) PRIMARY KEY,
    name varchar(255),
    created_at timestamp(6),
    active boolean,
    permission bytea
);

CREATE TABLE IF NOT EXISTS users (
    value varchar(255) PRIMARY KEY,
    created_at timestamp(6),
    suspended boolean,
    state smallint CHECK (state BETWEEN 0 AND 2)
);
