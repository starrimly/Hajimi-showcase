"""Find X8s read-only diagnostics. Nothing changes on the device.

shell is a bound device adapter with signature shell(command, timeout) -> str.
Raw Android dumps are reduced on the device before transfer where possible.
Estimate windows, missing values and storage units are retained for the UI.
"""
from __future__ import annotations

import csv
import datetime as dt
import json
import os
from pathlib import Path
import re
import tempfile
from collections import Counter, defaultdict


def _now():
    return dt.datetime.now().astimezone().isoformat(timespec="seconds")


def _match(pattern, text, convert=str):
    m = re.search(pattern, text, re.M)
    return convert(m.group(1)) if m else None


def _seconds(text):
    parts = re.findall(r"(\d+(?:\.\d+)?)\s*(ms|d|h|m|s)\b", text)
    if not parts:
        return None
    units = {"ms": .001, "d": 86400, "h": 3600, "m": 60, "s": 1}
    return sum(float(value) * units[unit] for value, unit in parts)


def _minutes(raw):
    sec = _seconds(raw)
    return round(sec / 60, 3) if sec is not None else None


def _gib_from_kib(kib):
    return round(kib / 2**20, 2) if kib is not None else None


def _cpu(raw):
    samples = []
    for line in re.findall(r"^cpu\s+([\d ]+)", raw, re.M):
        values = [int(x) for x in line.split()[:8]]
        if len(values) >= 4:
            samples.append((sum(values), sum(values[3:5])))
    if len(samples) >= 2:
        total = samples[-1][0] - samples[0][0]
        idle = samples[-1][1] - samples[0][1]
        if total > 0 and 0 <= idle <= total:
            return round((1 - idle / total) * 100, 1)
    return None


_VITALS = """head -n 1 /proc/stat 2>/dev/null
grep -E '^Mem(Total|Available):' /proc/meminfo
df -k /data
dumpsys -t 3 battery | grep -E 'powered:|^[ ]+(status|health|level|temperature|Max charging (voltage|current)):'
for k in cycle_count voltage_now current_now; do printf '%s=' "$k"; cat /sys/class/power_supply/battery/$k 2>/dev/null || echo; done
printf 'soh='; cat /sys/class/oplus_chg/battery/battery_soh 2>/dev/null || echo
dumpsys -t 3 thermalservice | grep -E 'Thermal Status:|Current temperatures|Temperature\\{.*mName=(CPU|SKIN|BATTERY),'
sleep 0.22
head -n 1 /proc/stat 2>/dev/null || echo end"""


def _vitals(raw):
    def num(key):
        return _match(r"^[ \t]*" + re.escape(key) + r"[:=][ \t]*(-?\d+)", raw, int)

    def thermal(name):
        body = raw.split("Current temperatures")[-1]
        found = re.findall(r"Temperature\{mValue=(-?[\d.]+),[^}]*mName=" + name + ",", body)
        return round(float(found[-1]), 1) if found else None

    total, avail = num("MemTotal"), num("MemAvailable")
    disk = re.search(r"^\S+\s+(\d+)\s+\d+\s+(\d+)\s+\d+%\s+/data(?:/\S*)?\s*$", raw, re.M)
    size, free = (map(int, disk.groups()) if disk else (None, None))
    status = num("status")
    volts, amps, voltage = num("Max charging voltage"), num("Max charging current"), num("voltage_now")
    temp = num("temperature")
    source = _match(r"^\s*(\w+) powered: true", raw)
    health = {1: "Unknown", 2: "Good", 3: "Overheat", 4: "Dead", 5: "Over voltage",
              6: "Failure", 7: "Cold"}.get(num("health"), "")
    soh = num("soh")
    data = dict(
        time=_now(), cpu=_cpu(raw),
        mem=round(100 * (1 - avail / total), 1) if total and avail is not None else None,
        memTotal=_gib_from_kib(total), memAvailable=_gib_from_kib(avail),
        temp=temp / 10 if temp is not None else thermal("BATTERY"),
        cpuTemp=thermal("CPU"), skinTemp=thermal("SKIN"), thermal=num("Thermal Status"),
        battery=num("level"), charging=(status == 2) if status in (2, 3, 4, 5) else None,
        chargeSource=source or "", power=(
            round(volts * amps / 1e12, 2)
            if source and volts and amps and min(volts, amps) > 0 else None),
        voltage=(round(voltage / (1e6 if voltage > 100000 else 1000), 3)
                 if voltage and voltage > 100 else None),
        cycles=num("cycle_count"), soh=soh if soh and 0 < soh <= 100 else None, health=health,
        storage=round(100 * (1 - free / size), 1) if size else None,
        storageTotal=_gib_from_kib(size), storageFree=_gib_from_kib(free), errors=[])
    for key, title in (("cpu", "CPU"), ("mem", "内存"), ("temp", "电池温度"),
                       ("battery", "电量"), ("storage", "存储")):
        if data[key] is None:
            data["errors"].append(title + "未读取")
    return data


def vitals(shell):
    """Single shell invocation. A disconnected ADB session raises to the caller."""
    return _vitals(shell(_VITALS, 12))


# Only package IDs with well-established display names are mapped. Unknown packages
# stay searchable and identifiable using their package name.
_NAMES = dict(line.split(" ", 1) for line in """app.podcast.cosmos 小宇宙
cn.starrim.x8mate 随行 X8
com.starrim.andriodhajimi Hajimi
bin.mt.plus MT 管理器
cloud.oneoh.oneboxn OneBox
cmb.pb 招商银行
cn.com.chsi.chsiapp 学信网
cn.wps.moffice_eng WPS Office
com.MobileTicket 铁路 12306
com.One.WoodenLetter 一个木函
com.alibaba.aliyun 阿里云
com.alibaba.android.rimet 钉钉
com.aliyun.tongyi 通义
com.android.email 电子邮件
com.android.systemui 系统界面
com.android.launcher 系统桌面
com.android.photopicker 照片选择器
com.android.vending Google Play 商店
com.coloros.assistantscreen 负一屏
com.oplus.appdetail 应用详情
com.apple.android.music Apple Music
com.autonavi.minimap 高德地图
com.azure.authenticator Microsoft Authenticator
com.baidu.input_oppo 百度输入法
com.baidu.netdisk 百度网盘
com.baidu.searchbox 百度
com.baidu.tieba 百度贴吧
com.bankcomm.Bankcomm 交通银行
com.cainiao.wireless 菜鸟
com.ccb.longjiLife 建行生活
com.chaoxing.mobile 学习通
com.chinamworld.bocmbci 中国银行
com.chinamworld.main 中国建设银行
com.coloros.alarmclock 时钟
com.coloros.backuprestore 备份与恢复
com.coloros.calculator 计算器
com.coloros.calendar 日历
com.coloros.compass2 指南针
com.coloros.familyguard 家庭守护
com.coloros.filemanager 文件管理
com.coloros.note 便签
com.coloros.ocrscanner 扫描
com.coloros.shortcuts 速览与快捷指令
com.coloros.soundrecorder 录音
com.coloros.translate 翻译
com.coloros.weather2 天气
com.coolapk.market 酷安
com.ct.client 中国电信
com.deepseek.chat DeepSeek
com.dianping.v1 大众点评
com.douban.frodo 豆瓣
com.duokan.phone.remotecontroller 万能遥控
com.eg.android.AlipayGphone 支付宝
com.farplace.qingzhuo 清浊
com.fenbi.android.servant 粉笔
com.finshell.wallet 钱包
com.github.android GitHub
com.google.android.apps.bard Gemini
com.google.android.apps.photos Google 相册
com.google.android.apps.photosgo Google 图库
com.google.android.calendar Google 日历
com.google.android.deskclock Google 时钟
com.google.android.googlequicksearchbox Google
com.google.android.inputmethod.latin Gboard
com.gotokeep.keep Keep
com.greenpoint.android.mc10086.activity 中国移动
com.hexin.android.futures 同花顺期货
com.hexin.plat.android 同花顺
com.heytap.health OPPO 运动健康
com.heytap.music 音乐
com.heytap.reader 阅读
com.hpbr.bosszhipin BOSS 直聘
com.hupu.games 虎扑
com.ichi2.anki AnkiDroid
com.iflytek.inputmethod 讯飞输入法
com.jingdong.app.mall 京东
com.job.android 前程无忧
com.kurogame.mingchao 鸣潮
com.larus.doubaom 豆包
com.liulishuo.engzo 不背单词
com.maimemo.android.momo 墨墨背单词
com.maimemo.markji.android 记忆卡片
com.manmanbuy.bijia 慢慢买
com.max.xiaoheihe 小黑盒
com.mcdonalds.gma.cn 麦当劳
com.memosmobile.app Memos
com.mi.health 小米运动健康
com.mojitec.mojidict MOJi 辞書
com.moonshot.kimichat Kimi
com.netease.cloudmusic 网易云音乐
com.netease.mobimail 网易邮箱大师
com.netease.uu UU 加速器
com.netease.uurouter UU 主机加速
com.okinc.okex.gp OKX
com.openai.chatgpt ChatGPT
com.oplus.consumerIRApp 红外遥控
com.oplus.melody 欢律
com.oppo.community OPPO 社区
com.plan.kot32.tomatotime 番茄 ToDo
com.quark.browser 夸克
com.salt.music Salt Player
com.sankuai.meituan.dispatch.crowdsource 美团众包
com.sankuai.meituan.takeoutnew 美团外卖
com.sdu.didi.psnger 滴滴出行
com.sf.activity 顺丰速运
com.sgshd.nearme.gamecenter 游戏中心
com.shizhuang.duapp 得物
com.sina.weibo 微博
com.sonelli.juicessh JuiceSSH
com.ss.android.auto 懂车帝
com.ss.android.lark 飞书
com.ss.android.ugc.aweme 抖音
com.starrim.gallery Starrim Gallery
com.suda.yzune.wakeupschedule WakeUp 课程表
com.taobao.idlefish 闲鱼
com.taobao.taobao 淘宝
com.tencent.androidqqmail QQ 邮箱
com.tencent.mm 微信
com.tencent.mobileqq QQ
com.tencent.mtt QQ 浏览器
com.tencent.qqmusic QQ 音乐
com.tencent.wegamex 掌上 WeGame
com.tencent.wemeet.app 腾讯会议
com.tencent.weread 微信读书
com.tencent.workbuddy.app WorkBuddy
com.tianyancha.skyeye 天眼查
com.tick.service 滴答清单
com.tmri.app.main 交管 12123
com.umetrip.android.msky.app 航旅纵横
com.unionpay 云闪付
com.v2ray.ang v2rayNG
com.valvesoftware.android.steam.community Steam
com.vgjump.jump Jump
com.wuba.zhuanzhuan 转转
com.x8bit.bitwarden Bitwarden
com.xiaomi.smarthome 米家
com.xingin.xhs 小红书
com.xunmeng.merchant 拼多多商家版
com.xunmeng.pinduoduo 拼多多
com.zhihu.android 知乎
ctrip.android.view 携程旅行
eu.darken.sdmse SD Maid SE
hk.alipay.wallet AlipayHK
io.ente.auth.independent Ente Auth
io.github.ccch1mneyyy.dsh_app DSH
io.homeassistant.companion.android Home Assistant
li.songe.gkd GKD
mark.via Via
me.mudkip.moememos Moe Memos
me.rerere.rikkahub RikkaHub
moe.shizuku.privileged.api Shizuku
net.gsantner.markor Markor
notion.id Notion
org.azahar_emu.azahar Azahar
org.gushiwen.gushiwen 古诗文网
tv.danmaku.bili 哔哩哔哩""".splitlines())


def _apps(text):
    apps = {}
    for pkg, uid in re.findall(r"^package:([A-Za-z0-9._]+)\s+uid:(\d+)", text, re.M):
        apps[pkg] = dict(
            pkg=pkg, name=_NAMES.get(pkg, pkg), uid=int(uid),
            launches=None, minutes=None, last="", size=None, cache=None,
            bg=None, offCpu=None, wake=None, mobile=None, wifi=None, permissions=[],
            boot=None, restricted=None, whitelisted=None, note="", art="")
    return apps


def _storage(text, apps):
    values = {}
    for line in text.splitlines():
        k, _, v = line.partition(": ")
        if k in ("Package Names", "App Sizes", "App Data Sizes", "Cache Sizes"):
            values[k] = json.loads(v)
    members = [values[k] for k in ("Package Names", "App Sizes", "App Data Sizes", "Cache Sizes")]
    if not members[0] or len(set(map(len, members))) != 1:
        raise ValueError("storage arrays incomplete")
    for pkg, code, data, cache in zip(*members):
        if pkg not in apps:
            continue
        if min(code, data) >= 0:
            apps[pkg]["size"] = round((code + data) / 2**30, 3)
        if cache >= 0:
            apps[pkg]["cache"] = round(cache / 2**30, 3)


def _usage(text, apps):
    # The first Android user block is the primary user. Ignore all clone profiles.
    primary = re.split(r"(?m)^[ \t]*In-memory daily stats[ \t]*$", text)
    main = primary[1] if len(primary) > 1 else text
    block = re.search(r'(?ms)^[ \t]*In-memory monthly stats\s+timeRange="(.*?)(?=^[ \t]*In-memory |\Z)', main)
    if not block:
        raise ValueError("monthly usage absent")
    monthly = block[1]
    if not re.match(r'[\d/ :.–-]+"\s', monthly) or 'totalTimeUsed="' not in monthly:
        raise ValueError("usage format unsupported")
    pattern = (r'package=(\S+) totalTimeUsed="([\d:]+)" lastTimeUsed="([^"]+)"'
               r'[^\n]*?appLaunchCount=(\d+)')
    found = 0
    for pkg, duration, date, launches in re.findall(pattern, monthly):
        if pkg not in apps:
            continue
        n = 0
        for part in duration.split(":"):
            n = n * 60 + int(part)
        apps[pkg].update(minutes=round(n / 60, 2), launches=int(launches),
                         last=date if not date.startswith("1970") else "")
        found += 1
    if not found:
        raise ValueError("no matched usage")
    return monthly.split('"', 1)[0]


def _mib(pair):
    result = 0.0
    for item in pair:
        match = re.fullmatch(r"([\d,.]+)\s*([KMGT]?)i?B", item, re.I)
        if not match:
            return None
        scale = {"": -2, "K": -1, "M": 0, "G": 1, "T": 2}
        result += float(match[1].replace(",", "")) * (1024 ** scale[match[2].upper()])
    return round(result, 4)


def _power(text, apps, report):
    by_uid = defaultdict(list)
    for row in apps.values():
        uid = row["uid"]
        if 10000 <= uid < 100000:
            by_uid[f"u0a{uid - 10000}"].append(row)
        by_uid[str(uid)].append(row)
    if "Time on battery:" not in text:
        raise ValueError("no battery stats")
    clock = _match(r"Start clock time:\s*(\d{4}-\d\d-\d\d-\d\d-\d\d-\d\d)", text)
    if clock:
        report["batteryWindow"] = clock[:10] + " " + clock[11:].replace("-", ":") + " 至采集时"
    for key, prefix in (("screenOffMinutes", "Time on battery screen off"),
                        ("screenOnMinutes", "Screen on"), ("batteryMinutes", "Time on battery")):
        raw = _match(r"^\s*" + prefix + r": ([^(,\n]+)", text)
        if raw:
            report[key] = _minutes(raw)
    report["totalOffCpu"] = _match(
        r"^ +\(on battery, screen off/doze\)[ \t]*\n\s+cpu:\s*([\d.]+)", text, float)
    energy, detail = [], []
    num = r"(?:\d+(?:\.\d+)?(?:[eE][+-]?\d+)?)"
    for line in text.splitlines():
        if (m := re.match(r"^  UID (\w+):\s*(" + num + ")(.*)", line)):
            energy = by_uid.get(m[1], [])
            for item in energy:
                item["bg"] = _match(r" bg:\s*(" + num + ")", m[3], float)
                item["totalPower"] = float(m[2])
                if len(energy) > 1:
                    item["sharedUid"] = True
        elif "(on battery, screen off/doze)" in line:
            for item in energy:
                item["offCpu"] = _match(r"\s+cpu=(" + num + ")", line, float)
        elif (m := re.match(r"^  (\w+):\s*$", line)):
            detail = by_uid.get(m[1], [])
            energy = []
        elif detail and "TOTAL wake:" in line:
            wake = _match(r"((?:[\d.]+(?:ms|d|h|m|s)\s+)+)actual background partial", line)
            if wake is not None:
                for item in detail:
                    item["wake"] = _minutes(wake)
        elif detail and (m := re.search(
                r"(Mobile|Wi-Fi) network: ([\d.,]+ ?[A-Za-z]+) received, ([\d.,]+ ?[A-Za-z]+) sent", line)):
            for item in detail:
                item["mobile" if m[1] == "Mobile" else "wifi"] = _mib((m[2], m[3]))


_PERMISSIONS = {
    "ACCESS_BACKGROUND_LOCATION": "后台定位", "ACCESS_FINE_LOCATION": "精确位置",
    "ACCESS_COARSE_LOCATION": "大致位置", "CAMERA": "相机", "RECORD_AUDIO": "麦克风",
    "READ_CONTACTS": "读取通讯录", "READ_CALL_LOG": "读取通话记录", "READ_SMS": "读取短信",
    "SEND_SMS": "发送短信", "READ_PHONE_STATE": "电话状态", "BLUETOOTH_SCAN": "蓝牙扫描",
    "READ_MEDIA_IMAGES": "读取图片", "READ_MEDIA_VIDEO": "读取视频", "READ_MEDIA_AUDIO": "读取音频",
    "READ_MEDIA_VISUAL_USER_SELECTED": "选定照片和视频", "READ_CALENDAR": "读取日历",
    "POST_NOTIFICATIONS": "发送通知", "BODY_SENSORS": "身体传感器",
}

_PERMISSION_CMD = (
    r"dumpsys -t 25 package packages | grep -E '^Packages:|^Hidden |^  Package \[|"
    r"^    User [0-9]+:|^      android\.permission\.RECEIVE_BOOT_COMPLETED: granted=true|"
    r"^        android\.permission\.(" + "|".join(_PERMISSIONS)
    + r"): granted=true' | cut -d: -f1"
)

_SPECIAL = {
    "SYSTEM_ALERT_WINDOW": "悬浮窗", "REQUEST_INSTALL_PACKAGES": "安装未知应用",
    "MANAGE_EXTERNAL_STORAGE": "管理全部文件", "GET_USAGE_STATS": "使用情况访问",
}
_SPECIAL_CMD = """for item in 'SYSTEM_ALERT_WINDOW allow' 'REQUEST_INSTALL_PACKAGES allow' 'MANAGE_EXTERNAL_STORAGE allow' 'GET_USAGE_STATS allow' 'RUN_ANY_IN_BACKGROUND ignore' 'RUN_ANY_IN_BACKGROUND deny'; do
echo "==$item"
cmd appops query-op --user 0 $item 2>&1 || echo ERROR
done
echo ==UIDS
dumpsys -t 15 appops | grep -E '^  Uid [^: ]+:|^      (SYSTEM_ALERT_WINDOW|REQUEST_INSTALL_PACKAGES|MANAGE_EXTERNAL_STORAGE|GET_USAGE_STATS|RUN_ANY_IN_BACKGROUND): mode='
echo ==IDLE
cmd deviceidle whitelist | grep '^user,' || echo END"""


def _permissions(text, apps):
    if not text.lstrip().startswith("Packages"):
        raise ValueError("unsupported permission format")
    row, user, count = None, None, 0
    for line in text.splitlines():
        if line.startswith("Hidden "):
            break
        if (m := re.match(r"^  Package \[([^\]]+)\]", line)):
            row, user = apps.get(m[1]), None
            continue
        if row is None:
            continue
        if line.startswith("    User "):
            user = line.split()[1].rstrip(":")
            if user == "0":
                count += 1
                if row["boot"] is None:
                    row["boot"] = False
                row["permissionsAvailable"] = True
        elif "android.permission." in line:
            flag = line.strip().split(".")[-1].split(":")[0]
            if "granted=false" in line:
                continue
            if flag == "RECEIVE_BOOT_COMPLETED" and user is None:
                row["boot"] = True
            elif user == "0" and flag in _PERMISSIONS:
                row["permissions"].append(_PERMISSIONS[flag])
    if count < len(apps):
        raise ValueError("incomplete package dump")


def _special(text, apps):
    ok = set()
    for part in text.split("==")[1:]:
        key, _, body = part.partition("\n")
        if re.search(r"(?im)^(?:error|failure|exception|permission denial)", body):
            continue
        if key == "UIDS":
            # query-op only includes package-mode grants. UID modes take precedence.
            # In particular, MANAGE_EXTERNAL_STORAGE is often set on the UID.
            by_uid = defaultdict(list)
            for row in apps.values():
                by_uid[str(row["uid"])].append(row)
                if 10000 <= row["uid"] < 100000:
                    by_uid[f"u0a{row['uid'] - 10000}"].append(row)
            matches = []
            for line in body.splitlines():
                if (m := re.match(r"^  Uid ([^: ]+):", line)):
                    matches = by_uid.get(m[1], [])
                    ok.add(key)
                elif matches and (m := re.match(r"^      ([A-Z_]+): mode=([a-z]+)", line)):
                    op, mode = m.groups()
                    if mode not in {"allow", "deny", "ignore", "errored"}:
                        continue
                    for row in matches:
                        if op == "RUN_ANY_IN_BACKGROUND":
                            row["restricted"] = mode != "allow"
                        elif op in _SPECIAL:
                            p = _SPECIAL[op]
                            if mode == "allow" and p not in row["permissions"]:
                                row["permissions"].append(p)
                            if mode != "allow" and p in row["permissions"]:
                                row["permissions"].remove(p)
        elif key == "IDLE":
            granted = set(re.findall("^user,([^,]+),", body, re.M))
            if granted:
                for row in apps.values():
                    row["whitelisted"] = row["pkg"] in granted
                ok.add(key)
        else:
            op = key.split(" ")[0]
            ok.add(key)
            for pkg in set(body.splitlines()) & apps.keys():
                if op in _SPECIAL:
                    apps[pkg]["permissions"].append(_SPECIAL[op])
                elif op == "RUN_ANY_IN_BACKGROUND":
                    apps[pkg]["restricted"] = True
    full = {"RUN_ANY_IN_BACKGROUND ignore", "RUN_ANY_IN_BACKGROUND deny"} <= ok
    if full:
        for row in apps.values():
            if row["restricted"] is None:
                row["restricted"] = False
    if not full or not {"IDLE", "UIDS"} <= ok or not {k + " allow" for k in _SPECIAL} <= ok:
        raise ValueError("partial app-op data")


_NETWORK_CMD = r"""echo ==WIFI
cmd wifi status | grep -iE '^Wifi is (enabled|disabled)$'
echo ==MOBILE
settings get global mobile_data
echo ==DNS
settings get global private_dns_mode
echo ==PROXY
p=$(settings get global http_proxy 2>/dev/null) || p=unknown
case "$p" in null|:0|'') echo empty;; unknown) echo unavailable;; *) echo configured;; esac
echo ==LINKS
cat /proc/net/dev 2>/dev/null | cut -d: -f1 | grep -E '^ *(tun|wg|ppp|lo)[0-9]*$'
echo ==ACTIVE
dumpsys -t 8 connectivity | grep -E '^ *(Active default network:|NetworkAgentInfo\{)' | grep -oE '(Active default network: [^ ]+|NetworkAgentInfo\{network\{[0-9]+\}|Transports: [A-Z_&]+)' || echo END"""


def _network(text):
    sections = {}
    for part in text.split("==")[1:]:
        key, _, body = part.partition("\n")
        sections[key.strip()] = body.strip()
    value = sections.get("WIFI", "").lower()
    wifi = {"wifi is enabled": True, "wifi is disabled": False}.get(value)
    mobile = {"0": False, "1": True}.get(sections.get("MOBILE"))
    dns = sections.get("DNS")
    network = dict(wifi=wifi, mobile=mobile, vpn=None, privateDns="",
                   proxy={"configured": True, "empty": False}.get(sections.get("PROXY")), active="")
    if dns in {"hostname", "off", "opportunistic"}:
        network["privateDns"] = dns
    interfaces = sections.get("LINKS", "").split()
    if "lo" in interfaces:
        network["vpn"] = any(re.fullmatch(r"(?:tun|wg|ppp)\d+", item) for item in interfaces)
    active = sections.get("ACTIVE", "")
    route = _match(r"Active default network: (\d+)", active)
    transports = re.findall(r"NetworkAgentInfo\{network\{(\d+)\}\s+Transports: ([A-Z_&]+)", active)
    if any("VPN" in mode for _, mode in transports):
        network["vpn"] = True
    for ident, mode in transports:
        if ident == route:
            network["active"] = mode
            break
    return network


def _frames(text):
    totals = defaultdict(lambda: [0, 0])
    for block in re.split(r"(?m)^\*\* Graphics info for pid ", text)[1:]:
        # Android emits process totals followed by per-surface subtotals. Count only the former.
        pkg = _match(r"^\d+ \[([\w.]+)(?::[^\]]+)?\]", block)
        total = _match(r"^Total frames rendered:\s*(\d+)", block, int)
        janky = _match(r"^Janky frames:\s*(\d+)", block, int)
        if pkg and total and janky is not None and 0 <= janky <= total:
            totals[pkg][0] += total
            totals[pkg][1] += janky
    return sorted((dict(pkg=pkg, name=_NAMES.get(pkg, pkg), total=total,
                         janky=jank, percent=round(100 * jank / total, 2))
                   for pkg, (total, jank) in totals.items()), key=lambda r: -r["total"])


def _art(text, apps):
    pkg = None
    status = {}
    for line in text.splitlines():
        if (m := re.match(r"^[ \t]*\[([\w.]+)\]$", line)):
            pkg = m[1]
        elif pkg in apps and pkg not in status and (m := re.search(r"\[status=([\w-]+)\]", line)):
            status[pkg] = m[1]
            apps[pkg]["art"] = m[1]
    counts = Counter(status.values())
    compiled = sum(counts[key] for key in ("speed", "speed-profile", "everything"))
    return dict(status=" · ".join(f"{k} {n}" for k, n in counts.most_common()) or "未读取",
                compiled=compiled if counts else None, total=len(status), counts=dict(counts))


def _note(row):
    flags = []
    if row.get("sharedUid"):
        flags.append("共享 UID，耗电和流量合计")
    if (row.get("offCpu") or 0) >= 10:
        flags.append("复查熄屏活动")
    if (row.get("wake") or 0) >= 10:
        flags.append("核对推送与后台唤醒")
    if (row.get("cache") or 0) >= .5:
        flags.append("可检查应用内缓存")
    if (row.get("size") or 0) >= 2 and row.get("minutes") is not None and row["minutes"] < 1:
        flags.append("前台不足一分钟，核对离线资源")
    elif (row.get("size") or 0) >= 10 and row.get("last"):
        try:
            days = (dt.date.today() - dt.date.fromisoformat(row["last"][:10])).days
            if days >= 14:
                flags.append("超过两周未在前台使用，核对离线资源")
        except ValueError:
            pass
    if set(row["permissions"]) & {"安装未知应用", "后台定位", "悬浮窗", "管理全部文件"}:
        flags.append("按需核对特殊权限")
    if row.get("restricted") and row.get("whitelisted"):
        flags.append("后台受限但在免休眠名单")
    return "，".join(flags)


_USAGE_CMD = r"""dumpsys -t 30 usagestats | grep -E '^  In-memory .* stats$|^  timeRange=|^ +package=.*totalTimeUsed='"""
_BATTERY_CMD = r"""dumpsys -t 20 batterystats --charged | grep -E '^  Time on battery|^  Start clock time|^  Screen on:|^  UID |^      \(on battery, screen off/doze\)|^ +cpu: |^  [a-z0-9]+:$|^    (TOTAL wake|Wi-Fi network|Mobile network)'"""
_DISK_CMD = r"""dumpsys -t 12 diskstats | grep -E '^(Package Names|App Sizes|App Data Sizes|Cache Sizes): '"""
_GFX_CMD = r"""dumpsys -t 18 gfxinfo | grep -E '^\*\* Graphics info|^Total frames rendered:|^Janky frames:'"""
_ART_CMD = r"""dumpsys -t 22 package dexopt | grep -E '^  \[[a-zA-Z0-9._]+\]$|^      [a-zA-Z0-9_]+: \[status='"""


def audit(shell):
    """Measure only the main user's third-party packages. No raw dumps are retained."""
    apps = _apps(shell("pm list packages -3 -U --user 0", 15))
    if not apps:
        raise RuntimeError("未能读取主用户应用清单，请确认已连接并授权。")
    report = dict(time=_now(), apps=[], usageWindow="", batteryWindow="", screenOffMinutes=None,
                  screenOnMinutes=None, batteryMinutes=None, totalOffCpu=None, network=_network(""),
                  frames=[], art=_art("", {}), errors=[])

    def measure(label, cmd, parser, timeout, key=None):
        try:
            result = parser(shell(cmd, timeout))
            if key and not result:
                raise ValueError("empty result")
            if key:
                report[key] = result
        except Exception:
            # Never leak a raw command, device identifier or service output to logs or UI.
            report["errors"].append(label + "未读取或不完整")

    measure("耗电", _BATTERY_CMD, lambda s: _power(s, apps, report), 26)
    measure("前台使用", _USAGE_CMD, lambda s: _usage(s, apps), 36, "usageWindow")
    measure("存储统计", _DISK_CMD, lambda s: _storage(s, apps), 18)
    measure("网络", _NETWORK_CMD, _network, 16, "network")
    measure("敏感权限", _PERMISSION_CMD, lambda s: _permissions(s, apps), 35)
    measure("特殊权限与后台限制", _SPECIAL_CMD, lambda s: _special(s, apps), 28)
    measure("画面统计", _GFX_CMD, _frames, 25, "frames")
    measure("ART 编译", _ART_CMD, lambda s: _art(s, apps), 30, "art")
    if not report["art"]["total"] and "ART 编译未读取或不完整" not in report["errors"]:
        report["errors"].append("ART 编译未读取或不完整")
    if all(v is None or v == "" for v in report["network"].values()):
        report["errors"].append("未能识别网络状态")
    for row in apps.values():
        row["permissions"] = list(dict.fromkeys(row["permissions"]))
        row["note"] = _note(row)
    report["apps"] = sorted(apps.values(), key=lambda r: (-(r["offCpu"] or 0), -(r["size"] or 0), r["pkg"]))
    return report




_COLUMNS = {
    "name": "应用", "pkg": "包名", "uid": "主用户 UID", "minutes": "统计期前台分钟",
    "launches": "统计期启动次数", "last": "统计期最后前台", "size": "应用总占用 GiB",
    "cache": "其中缓存 GiB", "offCpu": "电池供电熄屏 CPU 估算 mAh", "bg": "全窗口后台估算 mAh",
    "wake": "后台局部唤醒锁分钟", "mobile": "蜂窝收发 MiB", "wifi": "Wi-Fi 收发 MiB",
    "permissions": "已授予权限及特殊访问", "boot": "接收开机广播权限",
    "restricted": "后台 AppOps 限制", "whitelisted": "用户免休眠名单", "art": "ART 主包状态",
    "note": "复核建议",
}


def _format(value, missing=""):
    if value is None or value == "":
        return missing
    if isinstance(value, bool):
        return "是" if value else "否"
    if isinstance(value, list):
        return "、".join(value) if value else missing
    return str(value)


def _md(result):
    rows = result["apps"]

    def top(key):
        return sorted((r for r in rows if r.get(key) is not None),
                      key=lambda r: -r[key])[:8]

    def stat(key):
        return _format(result.get(key), "未读取")

    out = [
        "# OPPO Find X8s 应用体检", "",
        f"采集于 {result['time']}，主用户共 {len(rows)} 个第三方应用。CSV 保留全部应用和包名，"
        "空白表示该项没有可用记录。下列结果只读，未执行任何清理或调整。", "",
        "## 熄屏时的活动", "",
        f"电量统计窗口为 {stat('batteryWindow')}。其中电池供电 {stat('batteryMinutes')} 分钟，"
        f"亮屏 {stat('screenOnMinutes')} 分钟，熄屏 {stat('screenOffMinutes')} 分钟。"
        f"熄屏期间全机 CPU 估算耗电为 {stat('totalOffCpu')} mAh。", "",
        "| 应用 | 熄屏 CPU · mAh | 后台 · mAh | 后台局部唤醒锁 · 分 | 蜂窝 · MiB | Wi-Fi · MiB |",
        "| --- | ---: | ---: | ---: | ---: | ---: |",
    ]

    def line(row, fields):
        out.append("| " + " | ".join(_format(row.get(k), "—") for k in fields) + " |")

    for row in top("offCpu"):
        line(row, ("name", "offCpu", "bg", "wake", "mobile", "wifi"))
    out += [
        "", "后台列是整个统计窗口的后台估算值，可能包含插电时段。熄屏 CPU 列仅取电池供电时段，"
        "两列口径不同，不能相加。唤醒锁计时可能重叠，流量为收发之和。建议先在无需播放、导航或同步的"
        "时段复测，再决定是否收紧后台。即时通信、闹钟和穿戴设备可能依赖后台服务。", "",
        "## 占用较大的应用", "",
        f"系统前台使用窗口为 {stat('usageWindow')}。其中 {sum(r['minutes'] is not None for r in rows)} "
        f"个应用有使用统计，{sum(r['size'] is not None for r in rows)} 个应用有存储记录。", "",
        "| 应用 | 总占用 · GiB | 其中缓存 · GiB | 统计期前台 · 分 | 启动次数 | 最后前台 |",
        "| --- | ---: | ---: | ---: | ---: | --- |",
    ]
    for row in top("size"):
        line(row, ("name", "size", "cache", "minutes", "launches", "last"))
    out += ["", "总占用已包含缓存。存储快照可能滞后，实际可清理量请以应用内页面为准。"
            "前台使用时间很短也可能有离线音乐、账号、本地文件或同步任务，不能据此直接卸载。", "",
            "## 权限与后台", ""]
    for key, label in (("boot", "具有接收开机广播权限"), ("restricted", "后台 AppOps 处于限制状态"),
                       ("whitelisted", "位于用户免休眠名单")):
        known = [r for r in rows if r.get(key) is not None]
        names = [r["name"] for r in known if r.get(key)]
        shown = "、".join(names) if 0 < len(names) <= 12 else ""
        out.append(f"- {label}的应用共 {len(names)} 个" + (f"，包括{shown}。" if shown else "。")
                   if known else f"- {label}的应用数量未读取。")
    out += ["", "收到开机广播的权限只能说明应用具备相关能力。是否实际自启还取决于系统策略和应用状态。"
            "以下特殊访问建议结合实际功能逐项核对。", ""]
    for perm in ("后台定位", "悬浮窗", "安装未知应用", "管理全部文件", "使用情况访问"):
        names = [a["name"] for a in rows if perm in a["permissions"]]
        out.append(f"- {perm}共检出 {len(names)} 个" + (f"，包括{'、'.join(names)}。" if names else "。"))
    net = result.get("network", {})
    transport = {"CELLULAR": "蜂窝", "WIFI": "Wi-Fi", "VPN": "VPN",
                 "ETHERNET": "以太网"}.get(net.get("active"), net.get("active") or "未读取")
    out += [
        "", "## 网络与显示", "",
        f"默认网络为{transport}。"
        f"VPN 接口或活动 VPN 网络检测结果为{_format(net.get('vpn'), '未知')}，"
        f"全局 HTTP 代理配置检测结果为{_format(net.get('proxy'), '未知')}。"
        f"私人 DNS 模式为 {net.get('privateDns') or '未读取'}。报告不含代理地址。", "",
        f"ART 主包首条主架构编译记录分布为 {result['art']['status']}。"
        "verify 状态本身不能证明卡顿，也无需因此强制重编译。", "",
        "| 进程所属应用 | 渲染帧数 | 卡顿帧数 | 卡顿占比 % |", "| --- | ---: | ---: | ---: |",
    ]
    for row in result["frames"][:10]:
        line(row, ("name", "total", "janky", "percent"))
    out += ["", "画面数据来自系统已记录的进程总计，按渲染帧数排序。"
            "各应用统计时长可能不同，无法据此推断实时帧率。"]
    if result["errors"]:
        out += ["", "## 未完整读取的项目", ""] + ["- " + reason for reason in result["errors"]]
    return "\n".join(out) + "\n"


def _atomic_write(path, writer, encoding="utf-8"):
    tmp = None
    try:
        with tempfile.NamedTemporaryFile("w", encoding=encoding, newline="",
                                         dir=path.parent, delete=False) as fp:
            tmp = Path(fp.name)
            writer(fp)
        os.replace(tmp, path)
    finally:
        if tmp is not None:
            tmp.unlink(missing_ok=True)


def export_report(result, directory=None):
    """Export a local snapshot without raw dumps or account information."""
    dest = (Path(directory) if directory else Path(os.environ.get('LOCALAPPDATA') or Path.home())/'Hajimi'/'PhoneMaintenance'/'audit')
    dest.mkdir(exist_ok=True, parents=True)
    stamp = dt.datetime.fromisoformat(result["time"]).strftime("%Y%m%d-%H%M%S")
    base = dest / ("应用体检-" + stamp)

    def csv_rows(fp):
        def cell(value):
            # A spreadsheet should never evaluate a value as a formula.
            string = _format(value)
            return "'" + string if string.lstrip().startswith(("=", "+", "-", "@")) else string

        writer = csv.writer(fp)
        writer.writerow(_COLUMNS.values())
        writer.writerows([cell(row.get(k)) for k in _COLUMNS] for row in result["apps"])

    _atomic_write(base.with_suffix(".csv"), csv_rows, "utf-8-sig")
    _atomic_write(base.with_suffix(".md"), lambda fp: fp.write(_md(result)))
    _atomic_write(dest / "latest.json", lambda fp: json.dump(result, fp, ensure_ascii=False,
                                                           separators=(",", ":"), allow_nan=False))
    return {"csv": str(base.with_suffix(".csv")), "md": str(base.with_suffix(".md"))}
