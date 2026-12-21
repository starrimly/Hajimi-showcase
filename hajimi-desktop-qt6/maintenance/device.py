"""Find X8s 的本地 ADB 接口。所有写操作限于表中列出的项目，按硬件标识绑定。"""
from pathlib import Path
import hashlib, os, json, re, shutil, subprocess as sp, time, uuid
from datetime import datetime

ROOT=Path(__file__).resolve().parent
def data_directory():
    base=Path(os.environ.get('LOCALAPPDATA') or Path.home())/'Hajimi'/'PhoneMaintenance'
    locator=base/'storage-location.txt'
    if not locator.is_file():return base
    dest=Path(locator.read_text(encoding='utf-8-sig').strip())
    if not dest.is_absolute() or str(dest).startswith('\\\\') or dest == Path(dest.anchor):
        raise ValueError('维护目录需为本机数据文件夹。')
    return dest

DATA=data_directory()
DATA.mkdir(exist_ok=True,parents=True)
SNAP=DATA/'settings'
SNAP.mkdir(exist_ok=True)
ADB=next((str(f) for f in (ROOT/'scrcpy'/'adb.exe',
    Path(os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT') or ROOT)/'platform-tools'/'adb.exe',
    Path(shutil.which('adb') or ROOT)) if f.is_file()),'adb')
HIDDEN=getattr(sp,'CREATE_NO_WINDOW',0)
def now():
    return datetime.now().isoformat(timespec='seconds')

def save(path,value):
    path=Path(path)
    temp=path.with_suffix('.'+uuid.uuid4().hex+'.tmp')
    temp.write_text(json.dumps(value,ensure_ascii=False,indent=2),encoding='utf8')
    try:os.replace(temp,path)
    except OSError:
        temp.unlink(missing_ok=True)
        raise

def read(path,default=None):
    try:return json.loads(Path(path).read_text(encoding='utf-8-sig'))
    except (FileNotFoundError,ValueError):return default

def run(*args,timeout=35,stdin=None,binary=False):
    cp=sp.run([ADB,*args],capture_output=True,timeout=timeout,input=stdin,creationflags=HIDDEN)
    if cp.returncode:
        raise RuntimeError((cp.stderr or cp.stdout).decode('utf8','replace')[:210].strip() or 'ADB 执行失败')
    # Windows platform-tools may emit CRLF, including on shell section markers.
    return cp.stdout if binary else re.sub(r'\r+\n','\n',cp.stdout.decode('utf8','replace')).strip('\r\n')

class Phone:
    def __init__(self,serial):
        self.serial=serial
        self.guard()
    def shell(self,cmd,timeout=30):
        return run('-s',self.serial,'shell',cmd,timeout=timeout)
    def guard(self):
        raw=self.shell('getprop ro.product.model; getprop ro.serialno; getprop ro.build.display.id; am get-current-user',12).splitlines()
        if len(raw)!=4 or raw[0]!='PKT110' or raw[1].lower() in ('','unknown','null') or raw[3]!='0':
            raise RuntimeError('仅支持已授权的 PKT110 主用户，请在手机确认连接。')
        self.key=hashlib.sha256(raw[1].encode()).hexdigest()
        self.build=raw[2]
        binding=DATA/'device.json'
        if not binding.exists():
            if ':' in self.serial or '._adb' in self.serial:
                raise RuntimeError('第一次绑定请使用 USB。')
            save(binding,dict(key=self.key,model='PKT110',time=now()))
        if read(binding,{}).get('key')!=self.key: raise RuntimeError('设备与初始绑定不一致。')

def discover():
    return [line.split()[0] for line in run('devices','-l',timeout=8).splitlines()
            if re.search(r'^\S+\s+device\s+.*\bmodel:PKT110\b',line)]
def connect():
    found=discover()
    if not (DATA/'device.json').exists() and len(found)>1:
        raise RuntimeError('首次绑定仅连接一台 Find X8s。')
    if not found: raise RuntimeError('请连接 Find X8s，解锁并允许本机调试。')
    for serial in sorted(found,key=lambda s:(':' in s or '._adb' in s)):
        try:return Phone(serial)
        except RuntimeError:
            if len(found)==1:raise
    raise RuntimeError('没有找到绑定的 Find X8s。')

# label, namespace, allowed values; missing keys are never created by presets.
BASE={
 'keyguard_apk_show_pictorial':('乐划锁屏展示','system'),
 'app_recommend_channel':('应用推荐渠道','secure'),
 'operation_manual_recommended_settings':('使用手册推荐','secure'),
 'settings_personalize_recommendations':('个性化推荐','secure'),
 'key_recommend_service':('系统推荐服务','secure'),
 'key_com_opos_ads_user_permission':('广告个性化授权','secure'),
 'qs_scene_recommendation_enable':('快捷场景推荐','secure'),
 'is_mcs_upload':('MCS 上报选项','system'),
 'upload_apk_enable':('应用上传选项','global'),
 'send_action_app_error':('应用错误上报（全局）','global'),
 'secure_error':('应用错误上报（安全设置）','secure'),
 'key_game_usage_switch':('游戏使用统计','global')
}
TARGET=list(BASE)
BASE.update({
 'wifi_scan_always_enabled':('Wi-Fi 后台扫描','global'),
 'ble_scan_always_enabled':('蓝牙后台扫描','global'),
 'lock_screen_allow_private_notifications':('锁屏显示敏感内容','secure'),
 'clipboard_show_access_notifications':('读取剪贴板提醒','secure'),
 'high_performance_mode_on':('高性能模式','system'),
 'peak_refresh_rate':('屏幕刷新率上限','system'),
 'screen_off_timeout':('自动息屏','system'),
 'window_animation_scale':('窗口动画','global'),
 'transition_animation_scale':('过渡动画','global'),
 'animator_duration_scale':('动画时长','global')
})
def real(k):return 'send_action_app_error' if k=='secure_error' else k
# The exclusions are deliberate. No messaging, Bluetooth, health, network or notification permission changes.
PROFILE={
 'quiet':{k:'0' for k in TARGET},
 'motion75':{k:'0.75' for k in BASE if k.endswith('_scale')},
 'motion100':{k:'1.0' for k in BASE if k.endswith('_scale')},
 'motion50':{k:'0.5' for k in BASE if k.endswith('_scale')},
 'save':{'high_performance_mode_on':'0','peak_refresh_rate':'60.0','screen_off_timeout':'120000'},
 'balance':{'high_performance_mode_on':'0','peak_refresh_rate':'120.0','screen_off_timeout':'1800000'},
 'speed':{'high_performance_mode_on':'1','peak_refresh_rate':'120.0'}
}
LABEL={'quiet':'减少推荐和上报','save':'续航方案','balance':'均衡方案','speed':'性能方案'}
LABEL.update(motion75='动画倍率 0.75×',motion100='动画倍率 1×',motion50='动画倍率 0.5×')
PACKS={'com.oplus.contentportal':'内容推荐入口','com.coloros.operationManual':'使用手册','com.oplus.upgradeguide':'升级指南','com.oplus.vip':'会员服务','com.oppo.instant.local.service':'本地快应用服务','com.oplus.logtrial':'日志试用工具','com.debug.loggerui':'调试日志界面','com.mediatek.gnssdebugreport':'定位调试报告'}
def settings(p):
    vals={}
    for ns in ('system','secure','global'):
        keys=[k for k in BASE if BASE[k][1]==ns]
        regex='|'.join(real(k) for k in keys)
        raw=p.shell("settings --user 0 list "+ns+" | grep -E '^("+regex+")=' || true")
        group=dict(s.split('=',1) for s in raw.splitlines() if '=' in s)
        for k in keys:
            v=group.get(real(k))
            if v and re.fullmatch(r'-?\d{1,10}(?:\.\d{1,6})?',v):vals[k]=v
    if 'screen_off_timeout' not in vals:raise RuntimeError('读取系统设置失败，本次未继续。')
    for mode,value in [('-e','1'),('-d','0')]:
        for line in p.shell('pm list packages '+mode+' --user 0').splitlines():
            name=line.removeprefix('package:')
            if name in PACKS: vals[name]=value
    return vals

def archive(p,kind='手动备份',before=None,plan=None):
    vals=settings(p) if before is None else before
    entry=dict(id=datetime.now().strftime('%Y%m%d-%H%M%S-')+uuid.uuid4().hex[:5],
        time=now(),kind=kind,device=p.key,build=p.build,before=vals,plan=plan or {},status='已备份')
    save(SNAP/(entry['id']+'.json'),entry)
    return entry

def history():
    return [x for f in sorted(SNAP.glob('*.json'),reverse=True)[:50] if (x:=read(f))]
def setone(p,k,v):
    if k in PACKS:
        if v not in ('0','1'):raise ValueError('组件状态错误')
        p.shell('pm '+('enable' if v=='1' else 'disable-user')+' --user 0 '+k)
    elif k in BASE and re.fullmatch(r'-?\d{1,10}(?:\.\d{1,6})?',v):
        p.shell(f'settings --user 0 put {BASE[k][1]} {real(k)} {v}')
    else:raise ValueError('未知设置项')
def execute(p,req):
    p.guard()
    before=settings(p)
    mode=req.get('mode')
    if mode in PROFILE:
        label=LABEL[mode]
        target=PROFILE[mode]
        if mode=='speed':
            if 'high_performance_mode_on' not in before or not re.search(r'Thermal Status:\s*0\b',p.shell("dumpsys thermalservice | grep 'Thermal Status'")):
                raise RuntimeError('温控非正常或高性能开关不可用。')
    elif mode=='toggle':
        k=req['key']
        if (k not in PACKS and k not in TARGET) or req['value'] not in ('0','1'):raise ValueError('此项不能单独调整。')
        label=PACKS.get(k) or BASE[k][0]
        target={k:req['value']}
    elif mode=='restore':
        ent=next((x for x in history() if x['id']==req.get('id')),None)
        if not ent or ent['device']!=p.key or ent['build']!=p.build:raise ValueError('备份与本机或系统版本不匹配。')
        if not ent['plan'] and ent['kind']!='手动备份':raise ValueError('这条记录没有需要还原的修改。')
        label='恢复 '+ent['kind']
        target={k:ent['before'][k] for k in (ent['plan'] or ent['before']) if k in ent['before']}
    elif mode=='snapshot':return archive(p,'手动备份',before)
    else:raise ValueError('未知方案')
    missing=[k for k in target if k not in before]
    if missing and mode!='quiet':raise ValueError('设备缺少设置项 '+','.join(missing))
    changes={k:v for k,v in target.items() if k in before and before[k]!=v}
    entry=archive(p,label,before,changes)
    path=SNAP/(entry['id']+'.json')
    entry.update(skipped=missing,applied=[],failed=[])
    try:
        for k,v in changes.items():
            try:setone(p,k,v)
            except Exception as e:entry['failed'].append(k)
        time.sleep(.45)
        after=settings(p)
        entry['after']=after
        entry['applied']=[k for k,v in changes.items() if after.get(k)==v]
        entry['failed']=[k for k in changes if k not in entry['applied']]
        entry['status']='有项目未生效' if entry['failed'] else ('回读通过' if changes else '无需修改')
    except Exception:
        entry['status']='连接中断，需复核'
        raise
    finally:save(path,entry)
    return entry
if __name__=='__main__':
    import sys
    phone=connect()
    result=execute(phone,{'mode':sys.argv[1] if len(sys.argv)>1 else 'snapshot'})
    print(json.dumps({k:v for k,v in result.items() if k!='device'},ensure_ascii=False,indent=2))
