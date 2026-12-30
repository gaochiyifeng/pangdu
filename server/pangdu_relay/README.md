# 胖嘟 · 端到端加密盲中继服务（`pangdu_relay`）

纯 Python 3.9+ 标准库实现（**零第三方依赖**），监听本机端口 `127.0.0.1:18766`，由二号机 Nginx 提供 HTTPS / WSS 反代。

- WebSocket 帧实现改编自 `KangWang42/remote-ai`（MIT）`relay/websocket.py`，扩展支持 RFC 6455 二进制盲转发。
- 控制面握手与已授权手机白名单机制借鉴自 `stablyai/orca`（MIT）。
- 零明文盲转发原则借鉴自 `happier-dev/happier`（MIT）：中继不解密、不落盘、不记录日志。

## 本地运行与测试

```powershell
cd D:\手机端中转聊天软件\02-开发工作区\工程\portal
# 单元测试
D:\project\anaconda\anaconda\python.exe -m unittest pangdu_relay.test_relay -v
# 本机启动
py -3 -m pangdu_relay.relay --host 127.0.0.1 --port 18766
```

## 二号机 Nginx 与 systemd 参考配置（待用户确认后部署）

### 1. systemd 服务 (`/etc/systemd/system/pangdu-relay.service`)

```ini
[Unit]
Description=Pangdu E2EE Blind Relay
After=network.target

[Service]
Type=simple
User=www-data
WorkingDirectory=/opt/pangdu-portal
ExecStart=/usr/bin/python3 -m pangdu_relay.relay --host 127.0.0.1 --port 18766
Restart=always
RestartSec=3

[Install]
WantedBy=multi-user.target
```

### 2. Nginx 反代片段 (`/etc/nginx/snippets/pangdu-relay.conf`)

```nginx
location /pangdu-relay/ {
    proxy_pass http://127.0.0.1:18766/pangdu-relay/;
    proxy_http_version 1.1;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection "upgrade";
    proxy_set_header Host $host;
    proxy_buffering off;
    proxy_read_timeout 3600s;
    proxy_send_timeout 3600s;
    access_log off;
}
```

上线后 `curl https://relay.example.com/pangdu-relay/healthz` 返回 `{"ok":true,"service":"pangdu-relay",...}` 即就绪。电脑端中继地址填 `https://relay.example.com/pangdu-relay`。
