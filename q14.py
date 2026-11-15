import sqlite3
conn = sqlite3.connect(r"E:\workplace\yinyue\yinyue50b.db")
cur = conn.cursor()
for r in cur.execute("SELECT id,songName,artistName,verifiedOriginal,durationMs FROM music_entity WHERE id IN (1,3)"):
    print(r)
print("=== LINKS id=1,3 ===")
for r in cur.execute("SELECT id,musicId,platform,originTag,qualityLevel,priorityScore,artistKey FROM audio_link WHERE musicId IN (1,3) ORDER BY priorityScore DESC"):
    print(r)
