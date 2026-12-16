"""Serve one local ShuishuiCam build on a trusted home LAN for one hour."""

import argparse
import hashlib
import html
import http.server
import io
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import socket
import socketserver
import struct
import subprocess
import sys
import time
import zipfile


BASE = Path(__file__).resolve().parents[1]
APK = BASE / "ShuishuiCam.apk"
LOCAL = BASE / ".local"
PORT = 18767
PRIVATE = tuple(map(ipaddress.IPv4Network, ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")))
NODE = Path(r"C:\Program Files\nodejs\node.exe")
QR_MODULE = NODE.parent / "node_modules/npm/node_modules/qrcode-terminal/vendor/QRCode"


def adapters():
    """Read the local Windows adapter list, without probing any network host."""
    powershell = Path(os.environ["SystemRoot"]) / "System32/WindowsPowerShell/v1.0/powershell.exe"
    query = """
    $ErrorActionPreference = 'Stop'
    foreach ($nic in [System.Net.NetworkInformation.NetworkInterface]::GetAllNetworkInterfaces()) {
        if ($nic.OperationalStatus -ne 'Up') { continue }
        $props = $nic.GetIPProperties()
        $gateway = [int]($props.GatewayAddresses.Count -gt 0)
        foreach ($addr in $props.UnicastAddresses) {
            if ($addr.Address.AddressFamily -eq 'InterNetwork' -and $addr.IPv4Mask) {
                '{0}/{1} {2}' -f $addr.Address, $addr.IPv4Mask, $gateway
            }
        }
    }
    """
    info = subprocess.run([str(powershell), "-NoProfile", "-NonInteractive", "-Command", query],
                          capture_output=True, timeout=15, check=True)
    return [line.split() for line in info.stdout.decode("ascii").splitlines() if line.strip()]


def choose_ip(entries, requested=None):
    choices = []
    for cidr, gateway in entries:
        adapter = ipaddress.IPv4Interface(cidr)
        ip = str(adapter.ip)
        if not any(adapter.ip in block for block in PRIVATE):
            continue
        if requested is not None and ip != requested:
            continue
        # A large private network is not trusted in its entirety.
        prefix = max(24, adapter.network.prefixlen)
        choices.append((gateway == "1", ip, prefix))
    if not choices:
        raise ValueError("未找到匹配的本机私网 IPv4，请检查 Wi-Fi 或 --ip 指定的地址。")
    _, ip, prefix = max(choices)
    return ip, ipaddress.IPv4Network((ip, prefix), strict=False)


def get_token(directory):
    directory.mkdir(parents=True, exist_ok=True)
    path = directory / "update-token.txt"
    try:
        with path.open("x", encoding="ascii") as out:
            token = secrets.token_urlsafe(12)
            out.write(token)
    except FileExistsError:
        token = path.read_text(encoding="ascii").strip()
    if not re.fullmatch(r"[A-Za-z0-9_-]{16}", token):
        raise ValueError("已有更新口令格式异常。请移走 .local/update-token.txt 后再启动。")
    return token


def write_links(directory, url):
    from PIL import Image

    # Feed the URL through stdin, never on a subprocess command line.
    script = """
    const QR = require(process.argv[1]);
    const code = new QR(-1, require(process.argv[1] + '/QRErrorCorrectLevel').M);
    code.addData(require('fs').readFileSync(0, 'ascii'));
    code.make();
    process.stdout.write(JSON.stringify(code.modules));
    """
    result = subprocess.run([str(NODE), "-e", script, str(QR_MODULE)], input=url.encode("ascii"),
                            capture_output=True, timeout=15, check=True)
    matrix = json.loads(result.stdout)
    edge = len(matrix) + 8
    image = Image.new("L", (edge, edge), 255)
    for y, row in enumerate(matrix, 4):
        for x, dark in enumerate(row, 4):
            if dark:
                image.putpixel((x, y), 0)
    image.resize((edge * 12, edge * 12), Image.Resampling.NEAREST).save(directory / "update-qr.png")
    (directory / "update-url.txt").write_text(url + "\n", encoding="ascii")


def apk_version(data):
    """Read versionName from the APK's binary XML, not the editable source tree."""
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        xml = archive.read("AndroidManifest.xml")
    if xml[:4] != b"\x03\x00\x08\x00":
        raise ValueError("无法读取 APK 清单")
    pos = 8
    strings = []
    while pos < len(xml):
        kind, header, length = struct.unpack_from("<HHI", xml, pos)
        if not 8 <= header <= length <= len(xml) - pos:
            raise ValueError("APK 清单不完整")
        if kind == 0x0001:  # Android string pool. Manifest keys and versions are short.
            count, _, flags, start = struct.unpack_from("<IIII", xml, pos + 8)
            for i in range(count):
                off, = struct.unpack_from("<I", xml, pos + header + i * 4)
                p = pos + start + off
                if flags & 0x100:
                    p += 2 if xml[p] & 128 else 1  # UTF-16 character count
                    p += 2 if xml[p] & 128 else 1  # UTF-8 byte count
                    strings.append(xml[p:xml.index(b"\0", p)].decode("utf-8"))
                else:
                    units, = struct.unpack_from("<H", xml, p)
                    p += 2
                    if units & 0x8000:
                        units = ((units & 0x7fff) << 16) + struct.unpack_from("<H", xml, p)[0]
                        p += 2
                    strings.append(xml[p:p + units * 2].decode("utf-16-le"))
        elif kind == 0x0102:  # Root tag and typed attributes
            ext = pos + header
            _, name, start, stride, count = struct.unpack_from("<IIHHH", xml, ext)
            if strings[name] != "manifest" or stride < 20:
                break
            attrs = {}
            for i in range(count):
                attr = ext + start + i * stride
                key, = struct.unpack_from("<I", xml, attr + 4)
                if xml[attr + 15] == 3:
                    value, = struct.unpack_from("<I", xml, attr + 16)
                    attrs[strings[key]] = strings[value]
            if attrs.get("package") == "cn.shuishui.cam" and attrs.get("versionName"):
                return attrs["versionName"]
            break
        pos += length
    raise ValueError("请使用水水碗边相机的完整 APK 文件。")


def snapshot(path):
    if path.is_symlink():
        raise ValueError("安装包不能是符号链接。")
    data = path.read_bytes()
    try:
        return data, apk_version(data)
    except (zipfile.BadZipFile, struct.error, IndexError, KeyError, ValueError) as exc:
        raise ValueError("安装包缺失或不完整，请重新构建后再试。") from exc


def page(data, version, download):
    digest = hashlib.sha256(data).hexdigest()
    size = f"{len(data) / 1024:.1f} KB" if len(data) < 1048576 else f"{len(data) / 1048576:.2f} MB"
    return f"""<!doctype html>
<html lang="zh-CN"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>水水碗边相机 · 安装更新</title>
<style>
*{{box-sizing:border-box}}body{{margin:0;background:#f6f3e9;color:#163f3a;
font:16px/1.65 system-ui,sans-serif;display:grid;min-height:100svh;place-items:center}}
main{{width:min(100%,440px);padding:32px 24px}}h1{{font-size:28px;margin:12px 0 0}}
.mark{{font-size:36px}}p{{margin:0 0 20px}}a{{display:block;text-align:center;
background:#176757;color:#fff;text-decoration:none;padding:15px;border-radius:16px;
font-weight:600;margin:26px 0 18px}}small,details{{display:block;font-size:14px;color:#516661}}
details{{margin-top:24px}}code{{overflow-wrap:anywhere}}
</style><main>
<div class="mark" aria-hidden="true">🐾</div>
<h1>水水碗边相机</h1>
<p>安卓安装包 · 版本 {html.escape(version)} · {size}</p>
<a href="{html.escape(download)}" download="ShuishuiCam.apk">下载 APK</a>
<small>下载完成后，点开安装包，按手机提示更新。请保留原应用，避免丢失未导出的片段。</small>
<details><summary>校验下载文件 · SHA-256</summary><code>{digest}</code></details>
</main></html>""".encode("utf-8")


class UpdateHandler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass  # Never log URLs containing the access token.

    def do_HEAD(self):
        self.do_GET()

    def do_GET(self):
        if self.headers.get_all("Host") != [self.server.authority]:
            self.send_error(400)
            return
        if self.path not in (self.server.home, self.server.download):
            self.send_error(404)
            return
        try:
            data, version = snapshot(self.server.apk)
        except (OSError, ValueError):
            self.send_error(503, "APK unavailable. Refresh after the build finishes.")
            return
        self.send_response(200)
        if self.path == self.server.download:
            self.send_header("Content-Type", "application/vnd.android.package-archive")
            self.send_header("Content-Disposition", 'attachment; filename="ShuishuiCam.apk"')
        else:
            data = page(data, version, self.server.download)
            self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'")
        self.end_headers()
        if self.command == "GET":
            self.wfile.write(data)


class UpdateServer(http.server.ThreadingHTTPServer):
    allow_reuse_address = False

    def __init__(self, address, network, token, apk):
        self.network = network
        self.home = f"/{token}/"
        self.download = self.home + APK.name
        self.apk = apk
        super().__init__(address, UpdateHandler)
        self.authority = f"{self.server_address[0]}:{self.server_address[1]}"
        self.url = f"http://{self.authority}{self.home}"

    def server_bind(self):
        if hasattr(socket, "SO_EXCLUSIVEADDRUSE"):
            self.socket.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        # Avoid HTTPServer's reverse DNS lookup. Only literal host addresses are used.
        socketserver.TCPServer.server_bind(self)

    def verify_request(self, request, client_address):
        return ipaddress.IPv4Address(client_address[0]) in self.network

    def get_request(self):
        connection, client = super().get_request()
        connection.settimeout(8)
        return connection, client

    def run_for(self, seconds):
        deadline = time.monotonic() + seconds
        while (left := deadline - time.monotonic()) > 0:
            self.timeout = min(1, left)
            self.handle_request()


def main():
    parser = argparse.ArgumentParser(description="在家庭局域网提供水水碗边相机安装包，60 分钟后自动关闭。")
    parser.add_argument("--ip", help="本机已配置的私网 IPv4")
    parser.add_argument("--show-qr", action="store_true", help="在本机打开二维码图片")
    args = parser.parse_args()
    ip, network = choose_ip(adapters(), args.ip)
    _, version = snapshot(APK)
    token = get_token(LOCAL)
    with UpdateServer((ip, PORT), network, token, APK) as server:
        write_links(LOCAL, server.url)
        print(f"水水碗边相机 {version} · 已在 {server.authority} 启动，限 {network}。")
        print(f"手机连接同一家庭 Wi-Fi，扫描 {LOCAL / 'update-qr.png'}")
        print(f"也可用手机浏览器打开 {LOCAL / 'update-url.txt'} 里的地址。")
        print("请勿分享二维码或地址。60 分钟后自动关闭，按 Ctrl+C 可提前结束。", flush=True)
        if args.show_qr:
            try:
                os.startfile(LOCAL / "update-qr.png")
            except OSError:
                print("未能自动打开图片，请手动打开上述二维码文件。", flush=True)
        server.run_for(3600)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        pass
    except (OSError, ValueError, ImportError, subprocess.SubprocessError) as exc:
        sys.exit(f"启动失败，请检查网络、端口和本机依赖。{exc}")
    print("更新服务已关闭。")
