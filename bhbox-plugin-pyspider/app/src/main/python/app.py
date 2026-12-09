"""Java 桥接层：Spider.java 经 callAttr 调用的全部入口。"""
import json
import os
import sys

import requests
from urllib.parse import quote, urlsplit

from runtime import Runtime

# SSL CA 由 Chaquopy 官方链路接管：java.android.initialize 的 initialize_ssl
# 懒触发会在首次 import ssl 时重写 SSLContext.set_default_verify_paths，
# 加载 files/chaquopy/cacert.pem，无需 Python 层兜底。
# stderr 已由官方 stream.initialize 转发到 logcat，Python 侧 print/logging 即可见。


def spider(cache, api):
    sys.stderr.write('pyspider: load %s\n' % api)
    if api.startswith('file://'):
        parsed = urlsplit(api)
        api = ('//' + parsed.netloc + parsed.path) if parsed.netloc else parsed.path
        runtime = Runtime(cache, api)
    else:
        path = cache + '/' + os.path.basename(urlsplit(api).path)
        download(path, api)
        runtime = Runtime(cache, path)
    runtime.prepare()
    spider_obj = runtime.spider()
    sys.stderr.write('pyspider: loaded %s entry=%s\n' % (api, runtime.entry))
    return spider_obj


def download(path, api):
    if api.startswith('http'):
        r = redirect(api)
        if r.status_code == 200:
            writeFile(path, r.content)
            return True
        else:
            return False
    else:
        writeFile(path, str.encode(api))
        return True


def writeFile(path, content):
    with open(path, 'wb') as f:
        f.write(content)


def redirect(url):
    rsp = requests.get(url, allow_redirects=False, verify=False)
    if 'Location' in rsp.headers:
        return redirect(rsp.headers['Location'])
    else:
        return rsp


def str2json(content):
    return json.loads(content)


def getDependence(ru):
    return ru.getDependence()


def init(ru, extend):
    try:
        ru.setExtendInfo(extend)
    except AttributeError:
        pass
    ru.init(extend)


def homeContent(ru, filter):
    result = ru.homeContent(filter)
    return json.dumps(result, ensure_ascii=False)


def homeVideoContent(ru):
    result = ru.homeVideoContent()
    return json.dumps(result, ensure_ascii=False)


def categoryContent(ru, tid, pg, filter, extend):
    result = ru.categoryContent(tid, pg, filter, str2json(extend))
    return json.dumps(result, ensure_ascii=False)


def detailContent(ru, array):
    result = ru.detailContent(str2json(array))
    return json.dumps(result, ensure_ascii=False)


def playerContent(vod, flag, id, vipFlags):
    player_dict = vod.playerContent(flag, id, str2json(vipFlags))
    if str(player_dict.get('parse')) == '1' and not player_dict.get('isVideo'):
        try:
            player_dict['isVideo'] = vod.isVideo()
        except AttributeError:
            pass
    if not player_dict.get('adRemove'):
        try:
            player_dict['adRemove'] = vod.adRemove()
        except AttributeError:
            pass

    # 有 adRemove参数并且不需要嗅探,并且地址以http开头.m3u8结尾 并且不是本地代理地址
    proxy_url = ''
    try:
        proxy_url = vod.getProxyUrl()
    except AttributeError:
        pass
    if player_dict.get('adRemove') and str(player_dict.get('parse')) == '0' \
            and str(player_dict.get('url')).startswith('http') and str(player_dict.get('url')).endswith('.m3u8') \
            and not str(player_dict.get('url')).startswith(proxy_url):
        # 删除字段并给url字段加代理
        adRemove = player_dict['adRemove']
        del player_dict['adRemove']
        player_dict['url'] = proxy_url + '&url=' + player_dict['url'] + f'&adRemove={quote(adRemove)}&name=1.m3u8'
    return json.dumps(player_dict, ensure_ascii=False)


def searchContent(ru, key, quick, pg="1"):
    result = None
    try:
        result = ru.searchContent(key, quick, pg)
    except TypeError as e:
        result = ru.searchContent(key, quick)
    return json.dumps(result, ensure_ascii=False)


def searchContentPage(ru, key, quick, pg="1"):
    result = ru.searchContentPage(key, quick, pg)
    return json.dumps(result, ensure_ascii=False)


def liveContent(ru, url):
    return ru.liveContent(url)


def localProxy(ru, param):
    return ru.localProxy(str2json(param))


def action(ru, action, value=None):
    result = ru.action(action, value)
    return json.dumps(result, ensure_ascii=False)


def destroy(ru):
    try:
        ru.destroy()
    except Exception:
        pass
    # 关闭源脚本的独立命名空间，回收模块与磁盘缓存
    try:
        ru.runtime.close()
        sys.stderr.write('pyspider: runtime closed\n')
    except Exception:
        pass
