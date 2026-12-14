# 密钥扫描报告 · 2026-12-14

推送前的例行检查。仓库此前因为搜索 key 被编进包而停更，所以这次把**全部历史提交**
扫了一遍，不只是当前工作树。

## 范围与方法

```bash
git rev-list --all --count                 # 21 个提交
git grep -n -I -E "<特征>" $(git rev-list --all)
```

`git grep` 逐个提交遍历对象库，`-I` 跳过二进制。扫的特征：

| 特征 | 正则 | 命中 |
| --- | --- | --- |
| Tavily key | `tvly-[A-Za-z0-9]` | 0 |
| Keenable key | `keen_[A-Za-z0-9]{8,}` | 0 |
| 通用长 key | `sk-[A-Za-z0-9]{20,}` | 0 |
| 构建注入赋值 | `(TAVILY\|KEENABLE)_API_KEY\s*=\s*"[^"]{8,}"` | 0 |
| 通用凭证赋值 | `(api[_-]?key\|apikey\|secret\|token)["']?\s*[:=]\s*"[A-Za-z0-9_\-]{16,}"` | 0（排除 example / test / placeholder 之后） |

另外核对 `secrets.properties` 从未进过版本库：

```bash
git log --all --oneline -- secrets.properties   # 无输出
```

## 忽略规则

```
.gitignore:9:/secrets.properties
.gitignore:10:/app/src/main/java/cn/wbphone/agent/Secrets.kt
.gitignore:2:/build/
```

签名文件（`tools/debug.keystore`）同样在忽略列表里。

## 结论

历史干净，无需轮换或重写历史，可以正常推送。

本次同步同时做了一件根治的事：搜索 key 从「构建时编进 APK」改成「安装后在
设置 › 搜索 API 自己填」（见 v1.7.87）。APK 里的字符串能被原样抠出来，
只要 key 在包里，公开仓库就一定会漏——所以不是这次没扫到就没事，而是从结构上不再放进去。
