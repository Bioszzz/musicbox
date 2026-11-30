#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
把壳的源码同步到公开库，再把 MusicBox.apk 挂到那边的发行版。

用法：
    python 安卓壳/发发行版.py                 # 同步 + 发版
    python 安卓壳/发发行版.py --dry-run        # 只看要做什么
    python 安卓壳/发发行版.py --no-sync        # 只发版，不动源码
    python 安卓壳/发发行版.py --notes-file x.md

为什么要同步：主库是私有的（里面有 tsv、歌单、歌词），壳的自动更新要一个
**匿名能下载**的地方，所以壳的源码和 APK 单独放公开库 Bioszzz/musicbox。
公开库里只有几个 Java 文件和构建脚本，没有任何曲库内容。

令牌按顺序找：安卓壳/.gitee_token → 项目根/音乐词元.txt → 环境变量 GITEE_TOKEN。
★ 令牌一律走 ?access_token= 查询参数，Gitee 不认 Authorization 头。
★ 绝不打印令牌内容。

附件名带版本号（MusicBox-0.0.4.apk），历史版本不会被同名覆盖，
壳里的自动更新也靠这个名字认版本。
"""
import io
import json
import os
import re
import shutil
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request
import uuid

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)

GITEE_API = "https://gitee.com/api/v5"
GITEE_REPO = "Bioszzz/musicbox"
BRANCH = "master"
APK = os.path.join(HERE, "MusicBox.apk")

# 本地那份公开库工作副本（和主库平级的兄弟目录）
PUBLIC_DIR = os.path.normpath(os.path.join(ROOT, os.pardir, "musicbox"))

# 同步到公开库的东西。一个字都不往外多拿。
SYNC_FILES = ["README.md", "AndroidManifest.xml", "build.sh", "发发行版.py"]
# res 是通知卡片的两张布局 + 进度条 drawable，必须跟上，否则公开库照 build.sh 编不出来
SYNC_DIRS = ["src", "res"]

GITIGNORE = """# 构建产物
build/
*.apk
*.idsig
debug.keystore
__pycache__/
*.pyc
"""


# ---------------------------------------------------------------- 版本号

def read_version():
    """从 AndroidManifest.xml 读 versionName / versionCode，单一来源。"""
    p = os.path.join(HERE, "AndroidManifest.xml")
    with io.open(p, encoding="utf-8") as f:
        txt = f.read()
    name = re.search(r'android:versionName="([^"]+)"', txt)
    code = re.search(r'android:versionCode="([^"]+)"', txt)
    if not name:
        raise SystemExit("[错误] AndroidManifest.xml 里找不到 versionName")
    return name.group(1), (code.group(1) if code else "?")


def tag_of(ver):
    return "apk-v" + ver


# ---------------------------------------------------------------- 令牌

def gitee_token():
    for path in (os.path.join(HERE, ".gitee_token"),
                 os.path.join(ROOT, "音乐词元.txt")):
        if os.path.isfile(path):
            with io.open(path, encoding="utf-8") as f:
                tok = f.read().strip()
            if tok:
                return tok, os.path.relpath(path, ROOT)
    tok = (os.environ.get("GITEE_TOKEN") or "").strip()
    if tok:
        return tok, "环境变量 GITEE_TOKEN"
    raise SystemExit(
        "[错误] 没有 Gitee 令牌。写进 安卓壳/.gitee_token 或项目根 音乐词元.txt。\n"
        "  生成地址 https://gitee.com/profile/personal_access_tokens ，权限勾 projects，"
        "仓库范围要包含 %s。" % GITEE_REPO)


def _api(url, token, method="GET", payload=None, raw=None, ctype=None):
    sep = "&" if "?" in url else "?"
    url = url + sep + "access_token=" + urllib.parse.quote(token)
    if raw is not None:
        data = raw
    elif payload is not None:
        data = json.dumps(payload).encode("utf-8")
    else:
        data = None
    headers = {"User-Agent": "musicbox-release"}
    if ctype:
        headers["Content-Type"] = ctype
    elif data is not None:
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=180) as r:
            body = r.read()
            return r.status, (json.loads(body.decode("utf-8")) if body else {})
    except urllib.error.HTTPError as e:
        return e.code, {"error": e.read().decode("utf-8", "replace")[:600]}


def _multipart(field, filename, blob, mime="application/vnd.android.package-archive"):
    """手搓 multipart —— Gitee 附件接口只收这个。filename 保持纯 ASCII。"""
    boundary = "----musicbox" + uuid.uuid4().hex
    out = [("--" + boundary + "\r\n").encode(),
           ('Content-Disposition: form-data; name="%s"; filename="%s"\r\n'
            % (field, filename)).encode(),
           ("Content-Type: %s\r\n\r\n" % mime).encode(),
           blob,
           ("\r\n--" + boundary + "--\r\n").encode()]
    return b"".join(out), "multipart/form-data; boundary=" + boundary


# ---------------------------------------------------------------- 同步公开库

def sync_public(ver, dry=False):
    """把壳源码拷到公开库工作副本，提交并推送。"""
    dst = PUBLIC_DIR
    if not os.path.isdir(os.path.join(dst, ".git")):
        print("[跳过同步] %s 不是 git 仓库（还没 clone 过？）" % dst)
        return False

    if dry:
        print("[dry-run] 会把 %s 和 %s/ 同步到 %s" % (SYNC_FILES, SYNC_DIRS, dst))
        return False

    for f in SYNC_FILES:
        s = os.path.join(HERE, f)
        if os.path.isfile(s):
            shutil.copy2(s, os.path.join(dst, f))
    for d in SYNC_DIRS:
        s = os.path.join(HERE, d)
        if os.path.isdir(s):
            shutil.copytree(s, os.path.join(dst, d), dirs_exist_ok=True)
    with io.open(os.path.join(dst, ".gitignore"), "w", encoding="utf-8") as f:
        f.write(GITIGNORE)

    def git(*a):
        return subprocess.run(["git"] + list(a), cwd=dst, capture_output=True,
                              text=True, encoding="utf-8", errors="replace")

    git("add", "-A")
    st = git("status", "--porcelain")
    if st.stdout.strip():
        git("commit", "-m", "同步壳源码 %s" % ver)
        print("公开库：已提交")
    else:
        print("公开库：没有变化")

    r = git("push", "origin", BRANCH)
    if r.returncode != 0:
        print("[错误] 推公开库失败：%s" % (r.stderr or r.stdout).strip()[:300])
        return False
    print("公开库：已推送 %s" % dst)
    return True


# ---------------------------------------------------------------- 发版

def default_notes(ver):
    return ("曲库壳 %s\n\n"
            "装法：把 APK 拷到手机点开，允许一次「安装未知来源」。\n\n"
            "前提：Termux 里执行过一次\n"
            "`echo allow-external-apps=true >> ~/.termux/termux.properties` 然后重启 Termux。\n"
            % ver)


def main(argv):
    ver, code = read_version()
    tag = tag_of(ver)
    asset_name = "MusicBox-%s.apk" % ver
    dry = "--dry-run" in argv

    print("版本 %s（versionCode %s）  附件 %s" % (ver, code, asset_name))
    if not os.path.isfile(APK):
        raise SystemExit("[错误] 没有 %s，先跑 sh 安卓壳/build.sh" % APK)
    size = os.path.getsize(APK)

    notes = None
    if "--notes-file" in argv:
        p = argv[argv.index("--notes-file") + 1]
        with io.open(p, encoding="utf-8") as f:
            notes = f.read().strip()
    notes = notes or default_notes(ver)

    if dry:
        print("[dry-run] tag=%s  branch=%s  apk=%d 字节" % (tag, BRANCH, size))
        sync_public(ver, dry=True)
        return 0

    if "--no-sync" not in argv:
        sync_public(ver, dry=False)

    token, src = gitee_token()
    print("令牌来源：%s（长度 %d，不打印内容）" % (src, len(token)))
    base = "%s/repos/%s" % (GITEE_API, GITEE_REPO)

    # 1) 同 tag 的发行版存在就复用
    #    ★ Gitee 查不到时返回 HTTP 200 + 字面量 null，不能拿状态码判断存在性。
    _c, info = _api("%s/releases/tags/%s" % (base, tag), token)
    rid = info.get("id") if isinstance(info, dict) else None
    if rid:
        print("已有 %s 的发行版（id=%s），复用" % (tag, rid))
        _api("%s/releases/%d" % (base, rid), token, method="PATCH",
             payload={"body": notes, "name": "曲库壳 %s" % ver})
    else:
        _c, info = _api("%s/releases" % base, token, method="POST", payload={
            "tag_name": tag,
            "name": "曲库壳 %s" % ver,
            "body": notes,
            "target_commitish": BRANCH,
            "prerelease": False,
        })
        rid = info.get("id") if isinstance(info, dict) else None
        if not rid:
            _c2, _i2 = _api("%s/releases/tags/%s" % (base, tag), token)
            rid = _i2.get("id") if isinstance(_i2, dict) else None
        if not rid:
            print("[错误] 建发行版失败 HTTP %s：%s"
                  % (_c, (info or {}).get("error") if isinstance(info, dict) else info))
            return 1
        print("已创建发行版（id=%s）" % rid)

    # 2) 同名附件先删
    _c, files = _api("%s/releases/%d/attach_files" % (base, rid), token)
    if isinstance(files, list):
        for a in files:
            if a.get("name") == asset_name:
                _api("%s/releases/%d/attach_files/%s" % (base, rid, a.get("id")),
                     token, method="DELETE")
                print("删掉旧附件：%s" % asset_name)

    # 3) 上传
    with open(APK, "rb") as f:
        blob = f.read()
    body, ctype = _multipart("file", asset_name, blob)
    _c, info = _api("%s/releases/%d/attach_files" % (base, rid), token,
                    method="POST", raw=body, ctype=ctype)
    if _c not in (200, 201):
        print("[错误] 上传失败 HTTP %s：%s" % (_c, (info or {}).get("error")))
        return 1
    url = info.get("browser_download_url") or info.get("download_url") or ""
    print("上传成功：%s（%d 字节）" % (url, len(blob)))
    print("发行版页：https://gitee.com/%s/releases/tag/%s" % (GITEE_REPO, tag))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
