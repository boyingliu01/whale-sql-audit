"""证据脚本共用的 I/O 小工具。

原先是 analyze-phase-c.py 与 concurrency/analyze-concurrency.py 各写一份
read_json / read_text / sha256_file（jscpd 6 个 python 克隆里有 2 对来自这里）。
抽成一个模块的唯一目的是消除复制粘贴，**不改变任何行为**：三个函数的实现逐字节相同。

模块按文件加载（importlib 在测试里也是这么加载脚本的），所以同目录的调用方
用 path 插入 sys.path 的方式导入；导入失败时调用方保留自己的本地定义，
脚本仍可单独运行。
"""

import hashlib
import json

CHUNK_SIZE = 8192


def read_json(path):
    with open(path, encoding="utf-8") as handle:
        return json.load(handle)


def read_text(path):
    with open(path, encoding="utf-8") as handle:
        return handle.read()


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(CHUNK_SIZE), b""):
            digest.update(chunk)
    return digest.hexdigest()
