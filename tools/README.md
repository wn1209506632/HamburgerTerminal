# tools/ —— 本地门禁与质量基线

P0 安全网的「跑起来的那一半」。测试在 `app/src/test/`，门禁在这里。

## 一条命令

```bash
./tools/verify.sh                 # 全量：单测 + 对比度 + assembleDebug + lint + 棘轮
./tools/verify.sh --fast          # 只跑单测 + 棘轮（30s 级，改代码时用这个）
./tools/verify.sh --no-lint       # 跳过 lint
GRADLE_ARGS="--offline" ./tools/verify.sh   # 断网 / 冷缓存环境
```

退出码 `0` = 通过，`1` = 有阻断项，`2` = 参数/环境错误。

日志与审计产物只写这里，不落工程目录：

```
D:/Hermes/cache/runs/20261203-hamburger/phase-p0/
├── logs/verify-<时间戳>.log
└── evidence/contrast-report.md, contrast-report.csv
```

脚本里没有任何 `rm` / 递归删除 / 进程执行；测试源码里出现 `deleteRecursive(` 会被棘轮直接拦下。

## 真机自检：`ht_check.sh`

`ht_check.sh` 是**在真机上**回答「这个环境能不能跑脚本」的那一半门禁：身份 / root / 内置 bash+busybox /
系统工具 / SELinux / `/data/adb` 读写 / 退出码透传 / 每个 `.sh` 的真身（`\x7fELF` 还是 shebang）。

```bash
adb push tools/ht_check.sh /sdcard/ && adb shell sh /sdcard/ht_check.sh
```

也可以直接在 App 的文件列表里打开这个 `.sh` 执行（那样跑的是 App 自己的 PTY + 内置运行时，
比 `adb shell` 更接近用户现场）。输出整段贴回来，`[FAIL]` / `[MISS]` 行就是问题所在。


## 五道闸

| # | 闸 | 阻断 | 说明 |
|---|---|---|---|
| 1 | `:app:testDebugUnitTest` | 是 | 4 个纯 JVM 测试类 / 37 条断言 |
| 2 | 对比度审计产物归档 | 是 | `ContrastTest` 生成的 `contrast-report.md` |
| 3 | `:app:assembleDebug` | 是 | 编译 + 出包；`--fast` 跳过 |
| 4 | `:app:lintDebug` | 否 | 存量告警未清理，只归档不阻断 |
| 5 | 棘轮 | 是 | 症状计数不许涨、测试不许减、测试源码不许碰真实路径 |

## 棘轮（ratchet）语义

`quality-baseline.env` 里的数是**当前实测值**，不是目标值：

- `*_MAX`：实际 > 基线 → 红（债务在长）；实际 < 基线 → 绿 + 提示把基线调小，但不阻断。
- `*_MIN`：实际 < 基线 → 红（有人删测试/删断言来变绿）。

债务真的下降之后，手工执行 `./tools/verify.sh --print-baseline`，把输出贴回 `quality-baseline.env`。
不要为了让门禁变绿而抬基线 —— 基线是记账，不是目标。

## 为什么对比度测试是绿的

30 组色对里 8 组达标、22 组是**登记在案的债务**（对应审计 §3.3 实测表）。
测试对债务项断言「必须仍然不达标」：哪天有人把某一项修好了，测试立刻变红，
逼着把该条从 `DEBT` 升级成 `PASS` 断言。所以「改坏」和「修好」都会红，只有「原地不动」才是绿。
