import sqlite3
conn = sqlite3.connect(r"E:\workplace\yinyue\yinyue50.db")
cur = conn.cursor()
print("=== MUSIC_ENTITY ===")
for r in cur.execute("SELECT id,songName,artistName,verifiedOriginal,durationMs FROM music_entity LIMIT 10"):
    print(r)
print("=== AUDIO_LINK (top by score) ===")
for r in cur.execute("SELECT id,musicId,platform,originTag,qualityLevel,priorityScore FROM audio_link ORDER BY priorityScore DESC LIMIT 25"):
    print(r)
print("=== USER_SCRIPT ===")
for r in cur.execute("SELECT id,name,enabled,priority,lastTestOk FROM user_script"):
    print(r)
print("=== SEARCH_HISTORY ===")
for r in cur.execute("SELECT keyword FROM search_history"):
    print(r)
