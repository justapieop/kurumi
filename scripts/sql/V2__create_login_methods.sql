CREATE TABLE IF NOT EXISTS login_methods (
    id varchar(255) PRIMARY KEY,
    enabled boolean NOT NULL DEFAULT false,
    created_at timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP
);
