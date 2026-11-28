# 本地 HTTP 接口（端口 5488）

其他 app 可以通过 HTTP 调用本 app 的反推打标能力。服务由前台服务常驻运行，切后台、锁屏后依然可用。

## 开启方式

设置 → 本地 HTTP 接口：

- **启用 HTTP 接口**：开启后台服务（通知栏会显示运行状态，可点"停止服务"关闭）。
- **允许局域网访问**：
  - 关闭：只监听 `127.0.0.1`，仅本机 app 可访问，**不需要口令**。
  - 开启：监听 `0.0.0.0`，同一 Wi-Fi 下的设备可访问，**必须携带口令**（`X-Token` 请求头）。口令可在卡片里复制或重新生成。

## 接口

### GET /api/health
健康检查，不需要口令。

```bash
curl http://127.0.0.1:5488/api/health
```

### GET /api/models
列出可用打标模型。

```bash
curl -H "X-Token: <口令>" http://192.168.1.10:5488/api/models
```

### POST /api/tag
反推打标。两种传图方式任选其一：

**方式一：JSON（base64）**

```bash
curl -X POST http://127.0.0.1:5488/api/tag \
  -H "Content-Type: application/json" \
  -d '{"image_base64":"<base64>","model":"<模型id>","threshold":0.35}'
```

**方式二：直接发送图片字节**（`Content-Type: image/png` 等，参数走 query）

```bash
curl -X POST "http://192.168.1.10:5488/api/tag?model=<模型id>&threshold=0.35" \
  -H "Content-Type: image/png" -H "X-Token: <口令>" \
  --data-binary @test.png
```

参数说明：

| 参数 | 必填 | 说明 |
| --- | --- | --- |
| `model` | 否 | 模型 id，不传则使用 app 当前选中的模型 |
| `threshold` | 否 | 置信度阈值 0~1，默认 0.35 |

返回示例：

```json
{
  "model": "wd-eva02",
  "count": 3,
  "tags": [
    {"name": "1girl", "score": 0.98, "category": 0},
    {"name": "solo", "score": 0.91, "category": 0}
  ],
  "text": "1girl, solo"
}
```

`text` 是按分数排序后用逗号拼好的标签串，可直接使用。

## 鉴权与错误码

- 开启局域网访问时，除 `/api/health` 外都需要 `X-Token` 请求头（也支持 `?token=`）。
- 错误码：`400` 参数或图片无效，`401` 口令错误或缺失，`404` 路由不存在，`413` 图片超过 20MB，`500` 推理失败。
- 错误响应格式：`{"error": "说明"}`

## 注意

- 服务监听的是 HTTP（明文）。开启局域网访问时，口令在同一网络内是明文传输，请只在可信网络中使用。
- **仅本机模式不需要口令**，同一台手机上的任何 app 都能调用；服务不返回 CORS 头，浏览器里的网页无法跨域调用。
- 服务使用独立的推理引擎，首次请求或切换模型时会加载模型，耗时会比较长；闲置 5 分钟后自动释放模型内存，下次请求再重新加载。
- 图片最长边超过 2048 会自动降采样后再推理；请求体上限 20MB，支持 `Content-Length` 和 `Transfer-Encoding: chunked`。
- **Android 15 限制**：系统对这类后台服务限制为每 24 小时累计运行 6 小时，到点服务会自动停止，并把"启用 HTTP 接口"开关关闭，需要重新打开。
- 部分手机厂商会在息屏后杀后台或让 Wi-Fi 休眠，建议把本 app 加入电池优化白名单。
