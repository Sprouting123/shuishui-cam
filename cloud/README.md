# 水水云相册（服务端）

把手机 App 保存的片段自动上传到自己的云服务器，用手机或电脑浏览器登录后查看、播放、下载、删除。仅使用 Python 3 标准库（无第三方依赖），数据存在 SQLite 和本地磁盘里。

## 组成

- `server.py`：单文件 HTTP 服务（默认监听 `0.0.0.0:18080`，可在 `config.json` 改）。
  - 网页：`/login` 密码登录（PBKDF2 哈希 + HMAC 签名 Cookie，30 天有效）、`/clips` 片段列表（顶部显示手机电量条：电量百分比、充电中/已充满、N 分钟前更新，≤20% 未充电时标红；每段带勾选框，可全选本页后 `POST /clips/delete` 批量删除）、`/clip/<id>` 播放页（同样显示电量条；HTML5 `<video playsinline>`，iPhone Safari 可直接播放）、`/video/<id>` 视频流（支持 HTTP Range，拖动进度条正常）、`?download=1` 下载、单个删除与批量删除（均带 CSRF 校验）。
  - 接口：`POST /api/upload`（请求头 `X-Upload-Token` 校验上传口令，`Content-Length` 必填，流式写入临时文件后按 SHA-256 去重，解析 MP4 时长/分辨率/是否含音轨），`POST /api/status`（同样用 `X-Upload-Token` 校验，表单 `level=0..100&charging=0/1/2`，记录手机最新电量与充电状态，供网页显示），`GET /api/clips`（需登录），`GET /healthz` 健康检查。
  - 记录格式：`data/shuishui.db`（SQLite，含 `clips` 和单行 `device_status` 表；旧库启动时自动建表），视频文件 `data/videos/<id>.mp4`。磁盘剩余空间不足 512 MB 时拒绝上传（HTTP 507）并显示在页面上。
- `shuishui-web.service`：systemd 单元（`User=admin`，`ProtectSystem=strict`，`ReadWritePaths=/opt/shuishui/data`，`MemoryMax=300M`）。

## 部署步骤（Ubuntu 22.04 示例，纯 Python 3 即可）

```bash
# 1. 目录
sudo mkdir -p /opt/shuishui/data/videos /opt/shuishui/data/tmp
sudo chown -R <user>:<user> /opt/shuishui
chmod 750 /opt/shuishui

# 2. 复制 server.py 和 service 文件到服务器
scp cloud/server.py <user>@<server>:/opt/shuishui/server.py
scp cloud/shuishui-web.service <user>@<server>:/tmp/

# 3. 生成配置（密码用 PBKDF2 哈希保存，上传口令为随机 hex）
python3 - <<'PY'
import json, hashlib, secrets
password = "换成你的网站登录密码"
upload_token = secrets.token_hex(16)
salt = secrets.token_hex(16)
cfg = {
    "host": "0.0.0.0", "port": 18080, "data_dir": "/opt/shuishui/data",
    "password_salt": salt,
    "password_hash": hashlib.pbkdf2_hmac("sha256", password.encode(), bytes.fromhex(salt), 200000).hex(),
    "upload_token": upload_token, "session_secret": secrets.token_hex(32),
    "session_days": 30, "max_upload_bytes": 2147483648, "min_free_bytes": 536870912,
}
json.dump(cfg, open("/opt/shuishui/config.json", "w"))
print("upload_token =", upload_token)
PY
chmod 600 /opt/shuishui/config.json

# 4. 安装并启动 systemd 服务
sudo install -m 644 /tmp/shuishui-web.service /etc/systemd/system/shuishui-web.service
sudo systemctl daemon-reload
sudo systemctl enable --now shuishui-web
systemctl is-active shuishui-web        # active
curl -s http://127.0.0.1:18080/healthz  # ok
```

## 防火墙与访问

- 云厂商控制台的防火墙/安全组需要放行 TCP `18080`（本服务只读/写 `/opt/shuishui/data`，不改系统防火墙）。
- 浏览器访问 `http://<服务器IP>:18080/`，输入网站登录密码即可。
- 默认是 HTTP 明文。若服务器在境外/有已备案域名，建议在前面加 Caddy/Nginx 配 HTTPS 证书，再把地址改成 `https://...` 填进 App。国内大陆服务器 80/443 需域名备案，用非标准端口不受影响。
- 登录失败有每 IP 限流（10 分钟 8 次）。网站密码与上传口令请勿外传；泄露后修改 `config.json` 中对应字段并 `sudo systemctl restart shuishui-web`。

## App 侧配置

App（0.5+）在「我的片段」→「云同步」里填写：

- 服务器地址：`http://<服务器IP>:18080`
- 上传口令：上面脚本输出的 `upload_token`
- 仅 Wi-Fi 时上传（默认开）

之后保存的片段会在后台自动上传，启动 App 或回到前台时会自动补传本地尚未上传的片段；同一文件重复上传会被服务器按 SHA-256 去重。App 0.9 起还会在打开 App / 回到前台、开始值守时、值守期间每 5 分钟以及保存片段后上报手机电量与充电状态（同样遵守「仅 Wi-Fi」设置），网页顶部即可看到。

## 备份

需要备份/迁移时复制整个 `/opt/shuishui/data/`（SQLite 数据库 + `videos/` 视频文件）即可。
