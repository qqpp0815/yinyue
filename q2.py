import sqlite3
conn = sqlite3.connect(r"E:\workplace\yinyue\yinyue50b.db")
cur = conn.cursor()
print("=== USER_SCRIPT ===")
for r in cur.execute("SELECT id,name,enabled,priority,lastTestOk,createdAt FROM user_script"):
    print(r)
