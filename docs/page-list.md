# 网页列表的接口

在设置里填了“网页列表地址”后，App 会访问这个地址下的三个路径。请求都带 `X-Hub: 1`。

| 请求 | 用处 |
|---|---|
| `GET /api/state` | 取列表，格式见下面 |
| `POST /api/scan` | 点“重新扫描”时调用，内容是 `{"force":true}`，返回什么都行 |
| `GET /icons/<icon>` | 取图标，`icon` 只能有字母、数字和点 |

```json
{
  "pins": [
    {
      "title": "相册",
      "group": "常用",
      "icon": "photos.png",
      "status": { "ok": true },
      "urls": [{ "kind": "tailnet", "url": "http://nas:8080" }]
    }
  ],
  "nodes": [
    {
      "label": "NAS",
      "online": true,
      "ports": [
        { "kind": "web", "port": 8080, "title": "Photos", "note": "相册", "urls": [{ "kind": "tailnet", "url": "http://nas:8080" }] }
      ]
    }
  ]
}
```

- `pins` 是首页上面的快捷入口，`nodes` 是按机器分的列表，都可以是空数组。
- `urls` 里 `kind` 是 `tailnet` 的会用；是 `custom` 的，只要不是本机地址也会用。没有能用的地址就不显示。
- `ports` 只显示 `kind` 是 `web` 而且没有 `"hidden": true` 的。
