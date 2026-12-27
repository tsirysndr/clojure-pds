CREATE TABLE spaces (
  owner text NOT NULL REFERENCES accounts(did) ON DELETE CASCADE,
  uri text COLLATE BINARY NOT NULL,
  authority text NOT NULL,
  space_type text NOT NULL,
  policy text,
  rev text,
  deleted integer NOT NULL DEFAULT 0,
  PRIMARY KEY (owner, uri)
);

CREATE TABLE space_members (
  owner text NOT NULL,
  space text COLLATE BINARY NOT NULL,
  did text COLLATE BINARY NOT NULL,
  info text NOT NULL,
  PRIMARY KEY (owner, space, did),
  FOREIGN KEY (owner, space) REFERENCES spaces(owner, uri) ON DELETE CASCADE
);

CREATE TABLE space_records (
  owner text NOT NULL,
  space text COLLATE BINARY NOT NULL,
  path text COLLATE BINARY NOT NULL,
  cid text NOT NULL,
  content text NOT NULL,
  PRIMARY KEY (owner, space, path),
  FOREIGN KEY (owner, space) REFERENCES spaces(owner, uri) ON DELETE CASCADE
);

CREATE TABLE space_blob_refs (
  did text NOT NULL,
  space text COLLATE BINARY NOT NULL,
  path text COLLATE BINARY NOT NULL,
  cid text COLLATE BINARY NOT NULL,
  PRIMARY KEY (did, space, path, cid),
  FOREIGN KEY (did, space, path) REFERENCES space_records(owner, space, path) ON DELETE CASCADE
);

CREATE INDEX space_blob_ownership ON space_blob_refs(did, cid);
CREATE INDEX space_blob_listing ON space_blob_refs(did, space, cid);
