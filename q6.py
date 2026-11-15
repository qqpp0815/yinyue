import re
xml = open(r"E:\workplace\yinyue\ui50.xml", encoding="utf-8").read()
# 找 yongqi 历史条目的 bounds
for m in re.finditer(r'<node[^>]*text="([^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml):
    t = m.group(1)
    if t.strip():
        print(f"{t}  x={m.group(2)} y={m.group(3)} x2={m.group(4)} y2={m.group(5)}")
