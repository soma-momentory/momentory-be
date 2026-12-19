CREATE TABLE lock_timeout_probe AS SELECT current_setting('lock_timeout') AS seen;
