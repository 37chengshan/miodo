# 探针

两个临时探针（`ScratchQueueProbeTest`、`ScratchArchiveProbe`）已删除，未进提交。它们打印的原文抄在这里，
因为报告引用了这些数字。

## busy-race.log — `startScheduled` 走的是空闲分支

会话：`EngineSession(context, 立即返回的 planner, apps = 固定 Ready)`，无引擎。

```
PROBE busyRightAfterSend=true q=0
PROBE busyAfterSettling=false q=0 rows=[User, Thought, Task]
PROBE took=true qRightAfter=[]
```

`busyAfterSettling=false`：`send()` 那次运行在测试读 `busy` 之前就结束（无引擎 → 快速失败），
`startScheduledFor` 因此走 `beginScheduled`（空闲分支）直接开跑，返回 `true` 而队列为空。

## fresh-sessions.log — 同样形态的 80 次循环

```
FRESH[0] hostSame=true busyBefore=false busy=true rows=[User, Thought] q=[]
...（80 次全部相同）
FRESH RESULT bad=0 of 80
```

`send()` 之后 `busy=true` 是同步成立的；是**之后的运行结束**才把它清掉。所以"立刻读 busy"不是契约，
"测试别让这次运行有机会结束"才是。

## archive-sizes.log — 同一份内容两次 `tarBz2()`

```
PROBE size=810 sha=ca28ee610d12   ← 前 38 次
PROBE size=812 sha=b6dfa2177929   ← 跨秒后
PROBE distinct sizes=[810, 812]
```

CI 上是 `806/810`：同样是"后建的一次比先建的一次长"。

## tar-diff.log — 差异来自哪

```
PROBE tar.mtimeNull lenA=4608 lenB=4608 identical=false
PROBE first difference at 146
PROBE A[148..170]=020622? 0?...     ← tar 头 mtime 字段："02:06:22"
PROBE B[148..170]=020623? 0?...     ←                          "02:06:23"
PROBE tar.pinnedMtime identical=true len=4608
PROBE distinct tar sizes over 12 quick builds=[4608]
```

固定 mtime 后，12 次构建长度全同、字节全同。
