"""Hajimi's local, stdin-only maintenance process. One serial job runner, no TCP listener."""
from __future__ import annotations

import ipaddress
import json
import queue
import re
import subprocess
import sys
import threading
import time
from pathlib import Path
import os
import diagnostics
import media_tools
from device import (ADB, BASE, DATA, HIDDEN, LABEL, PACKS, PROFILE, ROOT, TARGET,
                    Phone, connect, discover, execute, history, now, read, run, save, settings)

WALL = ROOT/'Aurora.png'
SCRCPY = ROOT/'scrcpy'/'scrcpy.exe'
APK_ID = 'com.starrim.andriodhajimi'
MATE = APK_ID+'/.companion.CompanionActivity'
LAUNCH = {'watch':'com.heytap.health','buds':'com.heytap.headset','hajimi':APK_ID}
SCAN = DATA/'media'/'scan.json'
CHART = DATA/'trend.json'
ACTIONS = frozenset('check baseline settings media backup send wall mirror open appinfo notice art pair connect'.split())


def endpoint(address):
    host, port = address.strip().split(':')
    ip = ipaddress.IPv4Address(host)
    local = any(ip in ipaddress.ip_network(net) for net in ('10.0.0.0/8','192.168.0.0/16','172.16.0.0/12'))
    if not (local and port.isdecimal() and 1024 <= int(port) <= 65535):
        raise ValueError('请使用同一局域网内的 IPv4 地址和手机提供的端口。')
    return f'{ip}:{int(port)}'


def nearby(p):
    packages=set(p.shell('pm list packages --user 0').replace('package:','').splitlines())
    names=p.shell("dumpsys bluetooth_manager | grep -ioE 'Enco Free4|Watch X3( Mini)?' | sort -u || true").lower()
    reverse=run('-s',p.serial,'reverse','--list')
    port=re.search(r'\btcp:8765 tcp:(\d+)',reverse)
    apps=[key for key,pkg in LAUNCH.items() if pkg in packages]
    if APK_ID in packages:
        resolved=p.shell('cmd package resolve-activity --brief --user 0 -n '+MATE)
        if 'companion.CompanionActivity' in resolved:
            apps.append('mate')
    return dict(apps=apps,watch='watch x3' in names,buds='enco free4' in names,
                usb=port[1] if port else None)


def open_on_phone(p, key):
    if key=='mate':
        activity=MATE
    elif key in LAUNCH:
        pkg=LAUNCH[key]
        rows=p.shell('cmd package resolve-activity --brief --user 0 -a android.intent.action.MAIN '
                     '-c android.intent.category.LAUNCHER '+pkg).splitlines()
        if not rows or not re.fullmatch(re.escape(pkg)+r'/[A-Za-z0-9_.$]+',rows[-1]):
            raise ValueError('此手机没有可用的应用入口。')
        activity=rows[-1]
    else:
        raise ValueError('未识别的入口。')
    result=p.shell("am start --user 0 -n '"+activity+"'")
    if 'Error' in result or 'Exception' in result:
        raise RuntimeError('启动失败，请核对手机端版本与授权。')


def send_packet(msg):
    raw=json.dumps(msg,ensure_ascii=False,allow_nan=False,separators=(',',':'))
    sys.stdout.buffer.write(raw.encode('utf8')+b'\n')
    sys.stdout.buffer.flush()


class Engine:
    def __init__(self, emit=send_packet):
        self.emit=emit
        self.active=False
        self.phone=None
        self.state=dict(online=False,device='',build='',link='',busy='',note='',fail='',last='',v={},
            series=read(CHART,[])[-420:],apps=read(DATA/'audit'/'latest.json',{}),media=read(SCAN,{}),
            vals={},near={},baseline=read(DATA/'baseline.json',{}),wallpaper=str(WALL),directory=str(DATA),
            tools=dict(scrcpy=SCRCPY.is_file(),mate=True,ha=True),
            config=dict(keys={**{k:v[0] for k,v in BASE.items()},**PACKS},targets=TARGET,
                        packs=PACKS,profiles=PROFILE,labels=LABEL))
        self.refresh_history()
        if self.state['series']:
            self.state['v']=self.state['series'][-1]
        self.last_progress=0

    def refresh_history(self):
        self.state['history']=[{k:v for k,v in r.items() if k!='device'} for r in history()]

    def progress(self,text):
        self.state['note']=text[:260]
        if time.monotonic()-self.last_progress>0.8:
            self.last_progress=time.monotonic()
            self.emit(self.state)

    def sample(self,p):
        v=diagnostics.vitals(p.shell)
        if v.get('battery') is None and v.get('cpu') is None:
            raise RuntimeError('无法读取设备状态。')
        self.state['series']=(self.state['series']+[v])[-420:]
        self.state['v']=v
        save(CHART,self.state['series'])

    def check(self,p):
        self.state.update(device='OPPO Find X8s',build=p.build,
            link='无线 ADB' if ':' in p.serial or '._adb' in p.serial else 'USB',
            online=True,busy='连接体检',note='正在刷新本机状态',fail='')
        self.emit(self.state)
        self.sample(p)
        self.state.update(vals=settings(p),near=nearby(p))
        self.state['note']='正在核对应用、用量、权限、网络和编译状态…'
        self.emit(self.state)
        result=diagnostics.audit(p.shell)
        if not result.get('apps'):
            raise RuntimeError('未能读取应用，保留上次结果。')
        diagnostics.export_report(result,DATA/'audit')
        self.state.update(apps=result,last=now(),note='已检查 '+str(len(result['apps']))+' 个应用')
        if result.get('errors'):
            self.state['note']+=' · '+'；'.join(result['errors'])
        self.phone=p

    def poll(self):
        found=discover()
        if not found:
            self.phone=None
            self.state.update(online=False,link='',note='等待 USB 或无线调试连接。离线数据为上次结果。',fail='')
        elif self.phone is None or self.phone.serial not in found:
            self.check(connect())
        elif self.active:
            self.sample(self.phone)

    def wireless(self, name, args):
        ep=endpoint(args['address'])
        if name=='pair':
            pin=args.get('pin','')
            if not re.fullmatch(r'[0-9]{6}',pin):raise ValueError('请输入手机显示的六位配对码。')
            try:
                res=run('pair',ep,stdin=(pin+'\n').encode(),timeout=30)
            except RuntimeError:
                raise ValueError('配对未完成，核对配对端口和配对码。') from None
            if 'successfully paired' not in res.lower():raise ValueError('配对未完成。')
            return '已配对，请使用手机无线调试主页的连接端口。'
        if 'connected to' not in run('connect',ep,timeout=22):
            raise RuntimeError('连接失败，检查无线调试的连接端口。')
        try:Phone(ep)
        except Exception:
            run('disconnect',ep)
            raise
        return '设备已核对，USB 断开后自动改用无线连接。'

    def action(self,args):
        name=args.get('name')
        if name not in ACTIONS:raise ValueError('该操作不在维护范围内。')
        if name in ('pair','connect'):return self.wireless(name,args)
        p=connect()
        if name=='check':
            self.check(p)
            return self.state['note']
        if name=='baseline':
            self.sample(p)
            self.state['baseline']=dict(time=now(),v=self.state['v'],vals=settings(p))
            save(DATA/'baseline.json',self.state['baseline'])
            return '已记录当前状态'
        if name=='settings':
            try:r=execute(p,args)
            finally:self.refresh_history()
            self.state['vals']=settings(p)
            return r['kind']+' · '+r['status']+(' · 回读 '+str(len(r['applied']))+' 项' if r.get('applied') else '')
        if name=='media':
            self.state['media']=media_tools.scan(p.shell,self.progress)
            save(SCAN,self.state['media'])
            return '扫描已结束，未修改手机媒体。'
        if name=='backup':
            days=int(args['days'])
            if days not in (0,7,30,90):raise ValueError('无效备份范围。')
            b=media_tools.backup(p.shell,p.serial,self.progress,photos_only=True,fix_times=args.get('fix') is True,
                                 since_days=days,adb=ADB)
            return '备份完成 · 新增 {copied} · 跳过 {skipped} · 失败 {failed} · {path}'.format(**b)+' '.join(b.get('warnings',[])[:1])
        if name in ('send','wall'):
            path=WALL if name=='wall' else Path(args['path'])
            if not path.is_absolute() or str(path).startswith('\\\\'):
                raise ValueError('请选择本机文件。')
            r=media_tools.send_file(p.shell,p.serial,path,adb=ADB,
                        name='FindX8s-Aurora.png' if name=='wall' else path.name)
            return '已传送并校验 '+r['path']
        if name=='open':
            open_on_phone(p,args['app'])
            return '请查看手机界面。'
        if name=='mirror':
            if not SCRCPY.exists():raise RuntimeError('未部署 scrcpy 投屏组件。')
            app=subprocess.Popen([str(SCRCPY),'-s',p.serial,'--no-audio','--max-size=1600','--max-fps=45',
                '--no-clipboard-autosync','--window-title=Hajimi · Find X8s'],cwd=SCRCPY.parent,
                env=dict(os.environ,ADB=ADB),creationflags=HIDDEN,
                stdin=subprocess.DEVNULL,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
            time.sleep(1.2)
            if app.poll() is not None:raise RuntimeError('投屏未启动，请检查调试权限。')
            return '独立投屏窗口已启动，关闭该窗口即可结束投屏。'
        pkg=args['pkg']
        if not re.fullmatch(r'[A-Za-z0-9_.]+',pkg) or pkg not in {x['pkg'] for x in self.state['apps'].get('apps',[])}:
            raise ValueError('仅允许操作已体检的应用。')
        if name=='art':
            v=diagnostics.vitals(p.shell)
            if not (v['charging'] and (v['battery'] or 0)>=30 and v['thermal']==0 and v['temp'] is not None and v['temp']<37):
                raise ValueError('需充电中、温控正常、电量至少 30%、电池低于 37 ℃。')
            if 'Success' not in p.shell('cmd package compile -m speed-profile '+pkg,180):
                raise RuntimeError('系统未能完成编译。')
            return '编译请求成功，可重新体检核对。'
        arg='APP_NOTIFICATION_SETTINGS --es android.provider.extra.APP_PACKAGE ' if name=='notice' else 'APPLICATION_DETAILS_SETTINGS -d package:'
        response=p.shell('am start --user 0 -a android.settings.'+arg+pkg)
        if 'Error' in response:raise RuntimeError('系统未提供该入口。')
        return '已打开手机设置页，未修改权限。'

    def step(self,cmd=None):
        try:
            if cmd is None:
                self.poll()
            else:
                self.state.update(busy='处理中',note='正在执行，请稍候',fail='')
                self.emit(self.state)
                self.state['note']=self.action(cmd)
        except Exception as exc:
            if cmd is None:
                self.phone=None
                self.state.update(online=False,link='')
            if isinstance(exc,(RuntimeError,ValueError)) and 'Exception' not in str(exc):
                error=str(exc)[:170]
            elif isinstance(exc,subprocess.TimeoutExpired):error='设备响应超时。'
            elif isinstance(exc,PermissionError):error='本机维护目录不可写，请检查目录权限或位置。'
            elif isinstance(exc,FileNotFoundError):error='找不到所需的本机文件或组件。'
            else:error='操作未完成，请检查设备连接、版本和可用空间。'
            self.state.update(fail=error,note='')
        finally:
            self.state['busy']=''
            self.emit(self.state)


def main():
    engine=Engine()
    if '--self-check' in sys.argv:
        send_packet(dict(ok=True,embedded=(ROOT/'runtime/python.exe').is_file(),
            adb=Path(ADB).exists(),scrcpy=SCRCPY.exists(),wall=WALL.exists()))
        return
    events=queue.Queue()
    def receive():
        try:
            for line in sys.stdin.buffer:
                if len(line)>32768:continue
                try:msg=json.loads(line)
                except (ValueError,UnicodeError):continue
                if isinstance(msg,dict):events.put(msg)
        finally:events.put(None)
    threading.Thread(target=receive,daemon=True).start()
    engine.emit(engine.state)
    due=time.monotonic()
    while True:
        try:cmd=events.get(timeout=max(0,due-time.monotonic()))
        except queue.Empty:
            engine.step()
            due=time.monotonic()+(6 if engine.active else 24)
            continue
        if cmd is None:break
        if cmd.get('name')=='active':
            active=cmd.get('enabled') is True
            if active and not engine.active:due=time.monotonic()
            engine.active=active
        else:
            engine.step(cmd)
            due=time.monotonic()+3

if __name__=='__main__':
    try:main()
    except (BrokenPipeError,ConnectionResetError):pass
