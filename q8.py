import re
xml = open(r"E:\workplace\yinyue\ui51.xml", encoding="utf-8").read()
# 找可点击/可编辑节点
for m in re.finditer(r'<node[^>]*class="([^"]*)"[^>]*resource-id="([^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"[^>]*clickable="(true|false)"[^>]*focusable="(true|false)"', xml):
    cls, rid, x, y, x2, y2, click, focus = m.groups()
    if "EditText" in cls or click == "true":
        print(f"{cls} rid={rid} x={x} y={y} click={click} focus={focus}")
