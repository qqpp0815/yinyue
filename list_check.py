import re
xml = open(r"E:\workplace\yinyue\list-ui.xml", encoding="utf-8").read()
for m in re.finditer(r'<node[^>]*text="([^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml):
    t = m.group(1)
    if t.strip():
        print(f"{t}  x={m.group(2)} y={m.group(3)}")
