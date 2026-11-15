import re
# 直接看 NameCleaner.coreSongName 对歌手名的效果
# coreSongName: 去" + "、去feat、去括号内容、去"- 后缀"、去尾部装饰词
samples = [
    "周杰伦",           # 原唱歌手
    "周杰伦（Jay Chou）",  # 带别名
    "周杰伦 - 邓丽君",     # 合作
    "邓丽君、周杰伦",     # 多歌手
    "周杰伦 feat. 杨瑞代",
    "Various Artists",
    "陈奕迅",
    "陈奕迅 (Eason Chan)",
    "薛之谦",
]
import sys
sys.path.insert(0, r"E:\workplace\yinyue\core-domain\src\main\kotlin")
print("checking NameCleaner coreKey via kotlin is complex; simulating:")
# 模拟 coreSongName 对歌手的关键步骤: 去括号内容, 去-后缀, 去尾部装饰
def sim(raw):
    import re
    s = raw.strip()
    s = re.sub(r"\([^)]*\)|（[^）]*）", "", s)   # 去括号
    s = re.sub(r"\s*[-—–]\s*.*$", "", s)         # 去 - 后缀
    s = re.sub(r"(?i)\s*\(（\s*(?:插曲|主题曲|片尾曲|片头曲|宣传曲|推广曲|原声带|伴奏|ost|op|ed)\s*\)）?\s*$", "", s)
    return s.strip().lower()
for x in samples:
    print(f"{x!r} -> {sim(x)!r}")
