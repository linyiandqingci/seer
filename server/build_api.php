<?php
declare(strict_types=1);

/**
 * 云构建分发端。
 *
 * 职责只有三件：验登录、扣积分、把配置转给 GitHub Actions。
 * 编译在 Actions 里跑，这台机器不装 JDK、不装 gradle。
 *
 * 部署：把 config.sample.php 复制成 config.php 填好，放到同一目录。
 * 需要 PHP 7.4+，curl 扩展，可写的 data 目录。
 */

require __DIR__ . '/config.php';

header('Content-Type: application/json; charset=utf-8');
header('Cache-Control: no-store');

// ---------- 数据库 ----------
// 这里假设同一个站点里已有 db.php 提供 db() 函数；换成你自己的连接方式。
$__dbFound = false;
foreach ([__DIR__ . '/db.php', dirname(__DIR__) . '/db.php'] as $__c) {
    if (file_exists($__c)) { require_once $__c; $__dbFound = true; break; }
}

function out(array $d, int $code = 200): void {
    http_response_code($code);
    echo json_encode($d, JSON_UNESCAPED_UNICODE | JSON_UNESCAPED_SLASHES);
    exit;
}

// ---------- GitHub ----------
function gh(string $path, string $method = 'GET', ?array $body = null, int $timeout = 20): array {
    global $GH_TOKEN;
    $ch = curl_init('https://api.github.com' . $path);
    $headers = [
        'Authorization: Bearer ' . $GH_TOKEN,
        'Accept: application/vnd.github+json',
        'User-Agent: SeerCloud/1.0',
        'X-GitHub-Api-Version: 2022-11-28',
    ];
    if ($body !== null) {
        $headers[] = 'Content-Type: application/json';
        curl_setopt($ch, CURLOPT_POSTFIELDS, json_encode($body));
    }
    curl_setopt_array($ch, [
        CURLOPT_CUSTOMREQUEST  => $method,
        CURLOPT_RETURNTRANSFER => true,
        CURLOPT_HTTPHEADER     => $headers,
        CURLOPT_TIMEOUT        => $timeout,
    ]);
    $raw  = curl_exec($ch);
    $code = (int) curl_getinfo($ch, CURLINFO_HTTP_CODE);
    $err  = curl_error($ch);
    curl_close($ch);
    if ($raw === false) return ['_http' => 0, '_error' => $err];
    $json = json_decode($raw, true);
    if (!is_array($json)) $json = [];
    $json['_http'] = $code;
    return $json;
}

// ---------- 存储 ----------
function data_dir(): string {
    global $DATA_DIR;
    foreach ([$DATA_DIR, $DATA_DIR . '/jobs'] as $d) {
        if (!is_dir($d)) @mkdir($d, 0775, true);
    }
    return $DATA_DIR;
}

function read_json(string $file): ?array {
    if (!is_file($file)) return null;
    $raw = @file_get_contents($file);
    if ($raw === false || $raw === '') return null;
    $d = json_decode($raw, true);
    return is_array($d) ? $d : null;
}

function write_json(string $file, array $data): void {
    @file_put_contents($file, json_encode($data, JSON_UNESCAPED_UNICODE), LOCK_EX);
}

function job_id(): string {
    return bin2hex(random_bytes(8));
}

function queue_file(): string { return data_dir() . '/queue.json'; }

function load_queue(): array {
    $q = read_json(queue_file());
    if (!is_array($q)) $q = [];
    if (!isset($q['active']) || !is_array($q['active'])) $q['active'] = [];
    if (!isset($q['waiting']) || !is_array($q['waiting'])) $q['waiting'] = [];
    return $q;
}

// ---------- 用户与扣费 ----------
function auth_user(PDO $pdo, string $token): ?array {
    if ($token === '') return null;
    $st = $pdo->prepare('SELECT id, username, balance, unlimited FROM users WHERE token = ? AND token <> ""');
    $st->execute([$token]);
    $row = $st->fetch();
    return $row ?: null;
}

/**
 * 原子扣费：一条 SQL 同时做「判断够不够」和「扣」。
 * 先 SELECT 再 UPDATE 会有竞态——两个请求可能同时读到 500，都认为够，扣成负数。
 */
function charge(PDO $pdo, int $uid, int $cost): bool {
    $st = $pdo->prepare('UPDATE users SET balance = balance - ? WHERE id = ? AND balance >= ?');
    $st->execute([$cost, $uid, $cost]);
    return $st->rowCount() > 0;
}

function refund(PDO $pdo, int $uid, int $cost): void {
    $pdo->prepare('UPDATE users SET balance = balance + ? WHERE id = ?')->execute([$cost, $uid]);
}

function balance_of(PDO $pdo, int $uid): int {
    $st = $pdo->prepare('SELECT balance FROM users WHERE id = ?');
    $st->execute([$uid]);
    return (int) $st->fetchColumn();
}

// ---------- 队列 ----------
/**
 * 推进队列：把等待中的任务塞进 GitHub，直到活跃数到上限。
 *
 * 用 flock 的非阻塞模式做互斥，拿不到锁说明另一个请求正在推进，直接返回。
 * 这样不需要 crontab，也不需要常驻进程——任何一次 API 调用都会顺带推一下。
 */
function pump_queue(): void {
    global $MAX_RUNNING;

    $lf = @fopen(data_dir() . '/queue.lock', 'c');
    if (!$lf) return;
    if (!flock($lf, LOCK_EX | LOCK_NB)) { fclose($lf); return; }

    try {
        $q = load_queue();
        $changed = false;

        // 先清理已结束的活跃任务
        $alive = [];
        foreach ($q['active'] as $entry) {
            $job = (string) ($entry['job'] ?? '');
            $rec = read_json(data_dir() . '/jobs/' . $job . '.json');
            if ($rec === null) continue;

            $status = (string) ($rec['status'] ?? '');
            $age = time() - (int) ($rec['created'] ?? 0);

            // 超时释放：GitHub 那边可能已经失败但没写回来
            if ($status === 'waiting' || $status === 'building') {
                if ($age > 900) {
                    $rec['status'] = 'failed';
                    $rec['error'] = '构建超时';
                    write_json(data_dir() . '/jobs/' . $job . '.json', $rec);
                    $changed = true;
                    continue;
                }
                $alive[] = $entry;
            } else {
                $changed = true;
            }
        }
        $q['active'] = $alive;

        // 有空位就拉新任务
        while (count($q['active']) < $MAX_RUNNING && !empty($q['waiting'])) {
            $entry = array_shift($q['waiting']);
            $job = (string) ($entry['job'] ?? '');
            $rec = read_json(data_dir() . '/jobs/' . $job . '.json');
            if ($rec === null) { $changed = true; continue; }

            $res = gh('/repos/' . $GLOBALS['GH_OWNER'] . '/' . $GLOBALS['GH_REPO'] . '/dispatches', 'POST', [
                'event_type'     => $GLOBALS['GH_EVENT'],
                'client_payload' => $rec['payload'],
            ]);

            if (($res['_http'] ?? 0) === 204) {
                $rec['status'] = 'building';
                write_json(data_dir() . '/jobs/' . $job . '.json', $rec);
                $q['active'][] = ['job' => $job, 'start' => time()];
            } else {
                $rec['status'] = 'failed';
                $rec['error']  = '触发构建失败';
                write_json(data_dir() . '/jobs/' . $job . '.json', $rec);
                // 触发失败要退钱，否则用户觉得被坑了
                if (!empty($rec['uid'])) refund(db(), (int) $rec['uid'], (int) ($rec['cost'] ?? 0));
            }
            $changed = true;
        }

        if ($changed) write_json(queue_file(), $q);
    } finally {
        flock($lf, LOCK_UN);
        fclose($lf);
    }
}

/** 排队位次：不算正在跑的，只算排在前面的等待任务 */
function queue_position(string $job): array {
    $q = load_queue();
    $pos = 1;
    foreach ($q['waiting'] as $i => $e) {
        if (($e['job'] ?? '') === $job) { $pos = $i + 1; break; }
    }
    $avg = 165;
    $eta = (int) round($avg * $pos / max(1, $GLOBALS['MAX_RUNNING']));
    return [
        'position' => $pos,
        'ahead'    => max(0, $pos - 1),
        'waiting'  => count($q['waiting']),
        'active'   => count($q['active']),
        'eta'      => max(30, $eta),
    ];
}

// ---------- 入口 ----------
$action = $_GET['action'] ?? '';
$method = $_SERVER['REQUEST_METHOD'] ?? 'GET';

// ---------- 健康检查 ----------
if ($action === 'health') {
    $u = gh('/repos/' . $GH_OWNER . '/' . $GH_REPO);
    out([
        'ok'     => ($u['_http'] ?? 0) === 200,
        'github' => $u['_http'] ?? 0,
        'db'     => $__dbFound ? 'ok' : 'missing',
        'php'    => PHP_VERSION,
        'time'   => date('c'),
    ]);
}

// ---------- 提交构建 ----------
if ($action === 'build' && $method === 'POST') {
    pump_queue();

    $raw = file_get_contents('php://input');
    if ($raw === false || $raw === '') out(['ok' => false, 'error' => 'empty body'], 400);
    if (strlen($raw) > $MAX_CONFIG_BYTES) out(['ok' => false, 'error' => 'config too large'], 413);

    $req = json_decode($raw, true);
    if (!is_array($req)) out(['ok' => false, 'error' => 'invalid json'], 400);

    $device = trim((string) ($req['device'] ?? ''));
    if ($device === '') out(['ok' => false, 'error' => 'missing device'], 400);

    $mode = (string) ($req['mode'] ?? 'config');
    if ($mode !== 'config' && $mode !== 'source') out(['ok' => false, 'error' => 'bad mode'], 400);

    $cfg  = is_array($req['config'] ?? null) ? $req['config'] : [];
    $name = trim((string) ($cfg['name'] ?? 'My App'));
    $text = trim((string) ($cfg['text'] ?? ''));
    $pkg  = trim((string) ($cfg['package'] ?? 'com.example.app'));

    if (mb_strlen($name) > 24) out(['ok' => false, 'error' => '名称最多 24 个字'], 400);
    if (mb_strlen($text) > 200) out(['ok' => false, 'error' => '文案最多 200 个字'], 400);
    if (!preg_match('/^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*){2,}$/', $pkg)) {
        out(['ok' => false, 'error' => '包名格式不对，例如 com.example.app'], 400);
    }

    $url = '';
    if ($mode === 'source') {
        $url = trim((string) ($req['url'] ?? ''));
        // 只收 https，避免 file:// 之类把构建机带偏
        if (!preg_match('#^https://#i', $url)) out(['ok' => false, 'error' => '源码链接必须是 https'], 400);
    }

    if (!$__dbFound) out(['ok' => false, 'code' => 'DB', 'error' => '服务器未配置数据库'], 500);

    $token = trim((string) ($_SERVER['HTTP_X_SEER_TOKEN'] ?? ''));
    if ($token === '') $token = trim((string) ($req['token'] ?? ''));

    $pdo = db();
    $me  = auth_user($pdo, $token);
    if (!$me) out(['ok' => false, 'code' => 'LOGIN', 'error' => '请先登录'], 401);

    $isUnlimited = ((int) ($me['unlimited'] ?? 0) === 1);
    if (!$isUnlimited && !charge($pdo, (int) $me['id'], (int) $BUILD_COST)) {
        out([
            'ok'      => false,
            'code'    => 'NO_FISH',
            'error'   => '余额不足',
            'cost'    => (int) $BUILD_COST,
            'balance' => (int) $me['balance'],
        ], 402);
    }

    $job = job_id();
    $payload = [
        'job'    => $job,
        'mode'   => $mode,
        'url'    => $url,
        'config' => ['name' => $name, 'text' => $text, 'package' => $pkg],
    ];

    write_json(data_dir() . '/jobs/' . $job . '.json', [
        'job'     => $job,
        'status'  => 'waiting',
        'created' => time(),
        'uid'     => (int) $me['id'],
        'cost'    => $isUnlimited ? 0 : (int) $BUILD_COST,
        'payload' => $payload,
    ]);

    // 入队，然后立刻推一次
    $lf = @fopen(data_dir() . '/queue.lock', 'c');
    if ($lf) {
        if (flock($lf, LOCK_EX)) {
            $q = load_queue();
            $q['waiting'][] = ['job' => $job, 'at' => time()];
            write_json(queue_file(), $q);
            flock($lf, LOCK_UN);
        }
        fclose($lf);
    }
    pump_queue();

    $rec = read_json(data_dir() . '/jobs/' . $job . '.json');
    $status = (string) ($rec['status'] ?? 'waiting');
    $pos = queue_position($job);

    $resp = [
        'ok'      => true,
        'job'     => $job,
        'queued'  => $status === 'waiting',
        'cost'    => (int) $BUILD_COST,
        'balance' => $isUnlimited ? 1011 : balance_of($pdo, (int) $me['id']),
        'poll'    => '每 4-5 秒查一次 status',
    ];
    if ($status === 'waiting') {
        $resp['position'] = $pos['position'];
        $resp['ahead']    = $pos['ahead'];
        $resp['eta']      = $pos['eta'];
        $resp['waiting']  = $pos['waiting'];
    } else {
        $resp['eta'] = 165;
    }
    out($resp);
}

// ---------- 查询状态 ----------
if ($action === 'status') {
    pump_queue();

    $job = preg_replace('/[^a-f0-9]/', '', (string) ($_GET['job'] ?? ''));
    if (strlen($job) !== 16) out(['ok' => false, 'error' => 'bad job'], 400);

    $file = data_dir() . '/jobs/' . $job . '.json';
    $rec  = read_json($file);
    if (!$rec) out(['ok' => false, 'error' => 'job not found or expired'], 404);

    $status = (string) ($rec['status'] ?? '');

    if ($status === 'done') {
        out(['ok' => true, 'job' => $job, 'status' => 'done', 'url' => $rec['url']]);
    }
    if ($status === 'failed') {
        out(['ok' => true, 'job' => $job, 'status' => 'failed', 'error' => $rec['error'] ?? '构建失败']);
    }

    // 问一下 GitHub：这个 tag 的 Release 建出来没有
    $rel = gh('/repos/' . $GH_OWNER . '/' . $GH_REPO . '/releases/tags/' . $job);
    if (($rel['_http'] ?? 0) === 200) {
        $dl = 'https://github.com/' . $GH_OWNER . '/' . $GH_REPO
            . '/releases/download/' . rawurlencode($job) . '/app-debug.apk';
        $rec['status'] = 'done';
        $rec['url']    = $dl;
        write_json($file, $rec);
        out(['ok' => true, 'job' => $job, 'status' => 'done', 'url' => $dl]);
    }

    if ($status === 'waiting') {
        $pos = queue_position($job);
        out([
            'ok'     => true,
            'job'    => $job,
            'status' => 'queued',
            'queue'  => $pos,
        ]);
    }

    $elapsed = time() - (int) ($rec['created'] ?? 0);
    out(['ok' => true, 'job' => $job, 'status' => 'building', 'elapsed' => $elapsed]);
}

// ---------- 上传源码（内存中转到 Release，不落盘） ----------
if ($action === 'upload_source' && $method === 'POST') {
    $token = trim((string) ($_SERVER['HTTP_X_SEER_TOKEN'] ?? ''));
    if (!$__dbFound) out(['ok' => false, 'error' => 'db missing'], 500);
    $me = auth_user(db(), $token);
    if (!$me) out(['ok' => false, 'code' => 'LOGIN', 'error' => '请先登录'], 401);

    $name = preg_replace('/[^\w.\-]/', '', (string) ($_GET['name'] ?? 'source.zip'));
    if ($name === '') $name = 'source.zip';

    $fp = fopen('php://input', 'rb');
    if (!$fp) out(['ok' => false, 'error' => 'no body'], 400);
    $bytes = stream_get_contents($fp, $MAX_SOURCE_BYTES + 1);
    fclose($fp);
    if ($bytes === false || $bytes === '') out(['ok' => false, 'error' => '空文件'], 400);
    if (strlen($bytes) > $MAX_SOURCE_BYTES) out(['ok' => false, 'error' => '源码包超过 ' . ($MAX_SOURCE_BYTES / 1048576) . 'MB'], 413);
    if (substr($bytes, 0, 2) !== 'PK') out(['ok' => false, 'error' => '不是合法 zip'], 400);

    // 固定 tag 覆盖写，只留最近 3 个 asset，避免仓库无限增长
    $tag = 'src-cache';
    $rel = gh('/repos/' . $GH_OWNER . '/' . $GH_REPO . '/releases/tags/' . $tag);
    if (($rel['_http'] ?? 0) !== 200) {
        $rel = gh('/repos/' . $GH_OWNER . '/' . $GH_REPO . '/releases', 'POST', [
            'tag_name'         => $tag,
            'name'             => 'Source cache',
            'prune_branch'     => true,
        ]);
    }
    $releaseId  = (int) ($rel['id'] ?? 0);
    $uploadUrl  = (string) ($rel['upload_url'] ?? '');
    if ($releaseId <= 0 || $uploadUrl === '') out(['ok' => false, 'error' => '创建 Release 失败'], 502);

    // 旧的先删，只保留 2 个
    $assets = is_array($rel['assets'] ?? null) ? $rel['assets'] : [];
    if (count($assets) >= 3) {
        $old = array_slice($assets, 2);
        foreach ($old as $a) {
            gh('/repos/' . $GH_OWNER . '/' . $GH_REPO . '/releases/assets/' . (int) ($a['id'] ?? 0), 'DELETE');
        }
    }

    $uploadUrl = preg_replace('/\{.*\}$/', '', $uploadUrl) . '?name=' . rawurlencode($name);
    $ch = curl_init($uploadUrl);
    curl_setopt_array($ch, [
        CURLOPT_CUSTOMREQUEST  => 'POST',
        CURLOPT_RETURNTRANSFER => true,
        CURLOPT_TIMEOUT        => 120,
        CURLOPT_HTTPHEADER     => [
            'Authorization: Bearer ' . $GH_TOKEN,
            'Accept: application/vnd.github+json',
            'Content-Type: application/octet-stream',
            'User-Agent: SeerCloud/1.0',
        ],
        CURLOPT_POSTFIELDS     => $bytes,
    ]);
    $upRaw  = curl_exec($ch);
    $upCode = (int) curl_getinfo($ch, CURLINFO_HTTP_CODE);
    curl_close($ch);

    $up = is_string($upRaw) ? json_decode($upRaw, true) : null;
    if ($upCode !== 201 || !is_array($up)) {
        out(['ok' => false, 'error' => '上传到 GitHub 失败', 'http' => $upCode], 502);
    }

    out([
        'ok'      => true,
        'url'     => (string) ($up['browser_download_url'] ?? ''),
        'to'      => 'github',
        'size'    => strlen($bytes),
        'entries' => 0,
    ]);
}

out(['ok' => false, 'error' => 'unknown action'], 404);
