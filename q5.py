import re
xml = open(r"E:\workplace\yinyue\ui50.xml", encoding="utf-8").read()
for m in re.finditer(r'text="([^"]+)"', xml):
    t = m.group(1)
    if t.strip():
        print(t)
