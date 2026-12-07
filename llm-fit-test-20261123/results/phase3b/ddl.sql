CREATE TABLE "City" (
  rid text GENERATED ALWAYS AS IDENTITY NOT NULL,
  id bigint NOT NULL,
  name character varying,
  CONSTRAINT "City_pkey" PRIMARY KEY (id),
  CONSTRAINT "City_rid_key" UNIQUE (rid)
);

CREATE TABLE "Country" (
  rid text GENERATED ALWAYS AS IDENTITY NOT NULL,
  id bigint NOT NULL,
  name character varying,
  CONSTRAINT "Country_pkey" PRIMARY KEY (id),
  CONSTRAINT "Country_rid_key" UNIQUE (rid)
);

CREATE TABLE "Forum" (
  rid text GENERATED ALWAYS AS IDENTITY NOT NULL,
  id bigint NOT NULL,
  title character varying,
  CONSTRAINT "Forum_pkey" PRIMARY KEY (id),
  CONSTRAINT "Forum_rid_key" UNIQUE (rid)
);

CREATE TABLE "HAS_INTEREST" (
  id text GENERATED ALWAYS AS IDENTITY NOT NULL,
  source_id text NOT NULL,
  target_id text NOT NULL,
  CONSTRAINT "HAS_INTEREST_pkey" PRIMARY KEY (id),
  CONSTRAINT "HAS_INTEREST_source_id_fkey" FOREIGN KEY (source_id) REFERENCES "Person" (rid),
  CONSTRAINT "HAS_INTEREST_target_id_fkey" FOREIGN KEY (target_id) REFERENCES "Tag" (rid)
);

CREATE TABLE "HAS_MODERATOR" (
  id text GENERATED ALWAYS AS IDENTITY NOT NULL,
  source_id text NOT NULL,
  target_id text NOT NULL,
  CONSTRAINT "HAS_MODERATOR_pkey" PRIMARY KEY (id),
  CONSTRAINT "HAS_MODERATOR_source_id_fkey" FOREIGN KEY (source_id) REFERENCES "Forum" (rid),
  CONSTRAINT "HAS_MODERATOR_target_id_fkey" FOREIGN KEY (target_id) REFERENCES "Person" (rid)
);

CREATE TABLE "HAS_TYPE" (
  id text GENERATED ALWAYS AS IDENTITY NOT NULL,
  source_id text NOT NULL,
  target_id text NOT NULL,
  CONSTRAINT "HAS_TYPE_pkey" PRIMARY KEY (id),
  CONSTRAINT "HAS_TYPE_source_id_fkey" FOREIGN KEY (source_id) REFERENCES "Tag" (rid),
  CONSTRAINT "HAS_TYPE_target_id_fkey" FOREIGN KEY (target_id) REFERENCES "TagClass" (rid)
);

CREATE TABLE "IS_LOCATED_IN" (
  id text GENERATED ALWAYS AS IDENTITY NOT NULL,
  source_id text NOT NULL,
  target_id text NOT NULL,
  CONSTRAINT "IS_LOCATED_IN_pkey" PRIMARY KEY (id),
  CONSTRAINT "IS_LOCATED_IN_source_id_fkey" FOREIGN KEY (source_id) REFERENCES "Person" (rid),
  CONSTRAINT "IS_LOCATED_IN_target_id_fkey" FOREIGN KEY (target_id) REFERENCES "City" (rid)
);

CREATE TABLE "IS_PART_OF" (
  id text GENERATED ALWAYS AS IDENTITY NOT NULL,
  source_id text NOT NULL,
  target_id text NOT NULL,
  CONSTRAINT "IS_PART_OF_pkey" PRIMARY KEY (id),
  CONSTRAINT "IS_PART_OF_source_id_fkey" FOREIGN KEY (source_id) REFERENCES "City" (rid),
  CONSTRAINT "IS_PART_OF_target_id_fkey" FOREIGN KEY (target_id) REFERENCES "Country" (rid)
);

CREATE TABLE "KNOWS" (
  id text GENERATED ALWAYS AS IDENTITY NOT NULL,
  source_id text NOT NULL,
  target_id text NOT NULL,
  "sinceYear" integer,
  CONSTRAINT "KNOWS_pkey" PRIMARY KEY (id),
  CONSTRAINT "KNOWS_source_id_fkey" FOREIGN KEY (source_id) REFERENCES "Person" (rid),
  CONSTRAINT "KNOWS_target_id_fkey" FOREIGN KEY (target_id) REFERENCES "Person" (rid)
);

CREATE TABLE "Memory" (
  rid text GENERATED ALWAYS AS IDENTITY NOT NULL,
  agent character varying,
  content character varying,
  created bigint,
  id bigint NOT NULL,
  importance integer,
  kind character varying,
  subject bigint,
  CONSTRAINT "Memory_pkey" PRIMARY KEY (id),
  CONSTRAINT "Memory_rid_key" UNIQUE (rid)
);

CREATE TABLE "MemoryArchive" (
  rid text GENERATED ALWAYS AS IDENTITY NOT NULL,
  agent character varying,
  content character varying,
  created bigint,
  id bigint NOT NULL,
  importance integer,
  kind character varying,
  subject bigint,
  CONSTRAINT "MemoryArchive_pkey" PRIMARY KEY (id),
  CONSTRAINT "MemoryArchive_rid_key" UNIQUE (rid)
);

CREATE TABLE "Person" (
  rid text GENERATED ALWAYS AS IDENTITY NOT NULL,
  "birthYear" integer,
  "creationYear" integer,
  "firstName" character varying,
  gender character varying,
  id bigint NOT NULL,
  "lastName" character varying,
  CONSTRAINT "Person_pkey" PRIMARY KEY (id),
  CONSTRAINT "Person_rid_key" UNIQUE (rid)
);

CREATE TABLE "Tag" (
  rid text GENERATED ALWAYS AS IDENTITY NOT NULL,
  id bigint NOT NULL,
  name character varying,
  CONSTRAINT "Tag_pkey" PRIMARY KEY (id),
  CONSTRAINT "Tag_rid_key" UNIQUE (rid)
);

CREATE TABLE "TagClass" (
  rid text GENERATED ALWAYS AS IDENTITY NOT NULL,
  id bigint NOT NULL,
  name character varying,
  CONSTRAINT "TagClass_pkey" PRIMARY KEY (id),
  CONSTRAINT "TagClass_rid_key" UNIQUE (rid)
);
