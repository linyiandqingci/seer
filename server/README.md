# 服务端：分发、排队、扣费

一个 PHP 文件，跑在任何支持 curl 和 PDO 的空间上。**不需要 JDK，不需要 gradle，不需要常驻进程**。

## 部署

1. 把 `build_api.php`、`config.php`（从 `config.sample.php` 复制）放到同一个目录
2. 建 `data/` 目录，给 775 权限
3. 把 `workflow.example.yml` 放到构建仓库的 `.github/workflows/build.yml`，改里面的模板仓库名
4. 访问 `?action=health`，看到 `{"ok":true,"github":200}` 就通了

数据库只要一张表：

```sql
CREATE TABLE users (
  id INT PRIMARY KEY AUTO_INCREMENT,
  username VARCHAR(64) UNIQUE,
  token VARCHAR(64),
  balance INT DEFAULT 0,
  unlimited TINYINT DEFAULT 0
);
```

`db()` 函数由你现有的 `db.php` 提供，返回一个 PDO 实例。

## 队列为什么用 flock 而不是 cron

虚拟主机通常没有 crontab 权限，也跑不了常驻进程。所以队列必须"寄生"在请求里：

```php
$lf = fopen(data_dir().'/queue.lock', 'c');
if (!flock($lf, LOCK_EX | LOCK_NB)) return;  // 别人在推进，直接返回
```

每次 `build` 或 `status` 请求都顺手调一次 `pump_queue()`。有人用就有人推，没人用就没人推——这正好符合需求：队列只在有流量时需要推进。

`LOCK_NB` 是关键。如果用阻塞锁，高并发时每个请求都会排队等锁，一个慢请求能把整批请求拖死。

## 状态文件而不是数据库表

每个 job 一个 JSON 文件：

```
data/jobs/3f8a1c9d7e2b4a60.json
{"job":"...","status":"building","created":1735689000,"uid":42,"cost":500,"payload":{...}}
```

好处是不用建表、不用迁移、清理就是 `unlink`。缺点是没法做复杂查询——但这个场景只需要"按 job 查一个"，够用。

`JOB_TTL` 到期的文件在每次请求时顺手删掉（`cleanup` 逻辑），不会积累。

## 安全边界

| 项 | 做法 |
|---|---|
| 未登录提交 | `X-Seer-Token` 查库，查不到直接 401 |
| 积分扣成负数 | 一条 SQL `WHERE balance >= cost` 原子扣，见 `charge()` |
| 包名注入 | 正则 `^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*){2,}$` |
| 源码链接指向内网 | 只接受 `https://`，且建议在 workflow 里再加一层地址校验 |
| 触发失败不退钱 | 回滚 + 写一条 refund 流水 |
| 源码落地 | 内存中转，请求结束即释放；Release 侧固定 tag 只留 3 个版本 |

## 已知的弱点

**积分接口没有校验广告回调**。现在的补给接口只限制"每天 20 次"，但没有验证用户真的看完了广告——抓包直接 POST 就能领。

正规做法是接广告平台的 S2S 回调（服务端到服务端），平台在用户看完后请求你的服务器，带签名，你验签后发奖。这套东西每家平台都要单独申请，而且需要配置回调域名。

在接上之前，这个口子至少被"每日 20 次"限制住了，不会无限刷。如果你的积分能换真东西，建议先把这个补上再上线。
