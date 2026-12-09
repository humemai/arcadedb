CREATE EXTENSION vector;
CREATE TABLE person (rid bigint GENERATED ALWAYS AS IDENTITY UNIQUE, id bigint PRIMARY KEY, name text, age int, city text, created bigint);
CREATE TABLE knows (rid bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, source_id bigint NOT NULL REFERENCES person (rid) ON DELETE CASCADE, target_id bigint NOT NULL REFERENCES person (rid) ON DELETE CASCADE, since int);
CREATE INDEX knows_source ON knows (source_id);
CREATE INDEX knows_target ON knows (target_id);
CREATE TABLE follows (source_id bigint NOT NULL REFERENCES person (id) ON DELETE CASCADE, target_id bigint NOT NULL REFERENCES person (id) ON DELETE CASCADE, since int);
CREATE TABLE memory (rid bigint GENERATED ALWAYS AS IDENTITY UNIQUE, id bigint PRIMARY KEY, name text, age int, city text, created bigint, tags text[], meta jsonb, payload bytea, embedding vector(3));
