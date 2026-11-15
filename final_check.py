import re
xml = open(r"E:\workplace\yinyue\final-ui.xml", encoding="utf-8").read()
texts = [m.group(1) for m in re.finditer(r'text="([^"]+)"', xml) if m.group(1).strip()]
print("\n".join(texts[:20]))
