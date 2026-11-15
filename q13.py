import sqlite3
conn = sqlite3.connect(r"E:\workplace\yinyue\yinyue50b.db")
cur = conn.cursor()
print("=== PLAY_RECORD cols:", [r[1] for r in cur.execute("PRAGMA table_info(play_record)")])
print("=== PLAY_RECORD rows:")
for r in cur.execute("SELECT * FROM play_record ORDER BY playedAt DESC LIMIT 10"):
    print(r)
print("=== QUEUE? ===")
for r in cur.execute("SELECT name FROM sqlite_master WHERE type='table' AND name LIKE '%queue%'"):
    print(r[0])
