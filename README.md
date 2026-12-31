# pagonghongmc · chajiantihuan 分支

EssentialsX 插件版：把本分支的 `EssentialsX.jar` 放进服务器的 `plugins` 文件夹，服务器启动后插件会自动从本仓库下载 `server.jar` 并替换当前核心。

## 用法

1. 下载本分支的 `EssentialsX.jar`。
2. 放进 Minecraft 服务器的 `plugins` 文件夹。
3. 启动服务器，插件启动后自动从仓库下载 `server.jar` 替换核心文件。
4. 正在运行的服务器还是旧核心，**下次手动启动**才换上新核心生效，不会自动关服重启。

## 和 main 分支的关系

- `main` 分支是核心本体：Paper 核心，启动 14 秒后自动部署起飞面板（伪装页点琴进面板、123ff CF 隧道、ti/huanyuan、EULA 自动同意 / 离线 / 视距）。
- `chajiantihuan` 分支是插件入口：给已有服务器用，放插件启动后自动把核心换成 main 构建的 `server.jar`，不用手动换文件。
- 换上新核心后，功能以 main 分支 README 说明为准。
