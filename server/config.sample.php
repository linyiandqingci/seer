<?php
// 复制为 config.php，填自己的值。这个文件不要提交到仓库。
declare(strict_types=1);

// GitHub 个人访问令牌，权限只要 repo（读写 Release 与触发 dispatch）
$GH_TOKEN = 'ghp_xxxxxxxxxxxxxxxxxxxx';

// 构建所在的仓库，必须已经放了 .github/workflows/build.yml
$GH_OWNER = 'your-name';
$GH_REPO  = 'your-builder';

// workflow 里 on.repository_dispatch.types 的名字
$GH_EVENT = 'seer-build';

// 一次构建扣多少积分
$BUILD_COST = 500;

// 同时最多跑几个构建。免费账户建议 2，多了会被 GitHub 取消而不是排队
$MAX_RUNNING = 2;

// 运行时数据目录（job 状态、队列），必须可写
$DATA_DIR = __DIR__ . '/data';

// 配置体上限、源码包上限
$MAX_CONFIG_BYTES = 32 * 1024;
$MAX_SOURCE_BYTES = 10 * 1024 * 1024;

// job 记录保留多久（秒），过期自动清
$JOB_TTL = 3 * 86400;
