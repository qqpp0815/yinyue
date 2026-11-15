import re
xml = open(r"E:\workplace\yinyue\ui51.xml", encoding="utf-8").read()
for m in re.finditer(r'<node[^>]*class="([^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml):
    cls, x, y, x2, y2 = m.groups()
    if "EditText" in cls or "搜索" in m.group(0) or "editext" in cls.lower():
        print(f"{cls} x={x} y={y} x2={x2} y2={y2}")
