初次配置时的行为
取决于你点哪个按钮：

Merge（首次创建仓库时）：

创建本地 git 仓库
saveSettings — 保存当前 IDE 配置到磁盘
pull() — 从远程拉取配置到本地仓库
copyLocalConfig() — 把当前 IDE 配置文件写入仓库工作树
commit() — 提交
push() — 推送
效果：远程配置和本地配置合并。如果同一个文件两边都有修改，会弹出冲突解决对话框让你手动选择。

Overwrite Local：

创建本地仓库
resetToTheirs() — 从远程拉取，用远程内容完全覆盖本地
把远程配置应用到 IDE
效果：本地配置被远程完全替换。

Overwrite Remote：

创建本地仓库
copyLocalConfig() — 把当前 IDE 配置写入仓库
commit() + push(force=true) — 强制推送到远程
效果：远程配置被本地完全替换。

简单来说
想用远程的配置 → 点 Overwrite Local
想把本地配置推到远程 → 点 Overwrite Remote
想两边合并 → 点 Merge（有冲突会弹框）