import re
xml = open(r"E:\workplace\yinyue\ui50.xml", encoding="utf-8").read()
for m in re.finditer(r'<node[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"[^>]*text="([^"]*)"', xml):
    x,y,x2,y2,t = m.groups()
    if t.strip():
        print(f"x={x} y={y} text={t}")
