CREATE TABLE IF NOT EXISTS groups(id TEXT PRIMARY KEY, name TEXT, invite TEXT UNIQUE, owner TEXT);
CREATE TABLE IF NOT EXISTS devices(id TEXT PRIMARY KEY, grp TEXT, name TEXT, pubkey TEXT, status TEXT);
CREATE TABLE IF NOT EXISTS grants(source TEXT, viewer TEXT, PRIMARY KEY(source,viewer));
CREATE TABLE IF NOT EXISTS media(device TEXT, key TEXT, part TEXT, size INT, sha TEXT, meta TEXT,
 done INT DEFAULT 0, deleted INT DEFAULT 0, seq INT DEFAULT 0, at INT, PRIMARY KEY(device,key,part));
CREATE INDEX IF NOT EXISTS media_page ON media(device,seq);
CREATE TABLE IF NOT EXISTS trash(name TEXT PRIMARY KEY);
CREATE TABLE IF NOT EXISTS cursor(id INT PRIMARY KEY, n INT);
