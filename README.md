# spring-ai-rag-agent-manage

基于 Spring Boot 4 + Spring AI 2 的知识库管理后台骨架（Maven 多模块 parent 结构）。

## 技术栈

- Java 21
- Spring Boot 4.2.0
- Spring AI 2.1.0
- 本地大模型：Ollama（`qwen3:8b`）
- Maven 多模块

## 模块

| 模块 | 说明 |
|------|------|
| `spring-ai-rag-agent-manage` | 父工程，统一管理依赖与版本 |
| `spring-ai-rag-agent-manage-admin` | 管理后台应用（当前唯一可启动模块） |

后续功能（知识库、向量存储、Agent 配置等）按小模块继续拆分挂到父工程下。

## 前置条件

本地已运行 Ollama，且已拉取模型：

```bash
ollama list        # 应包含 qwen3:8b
ollama pull qwen3:8b   # 若未拉取
```

当前环境已确认存在：`qwen3:8b`、`qwen3-embedding:0.6b`（后续做 RAG 向量化可直接用）、`qwen2.5vl:7b`。

## 启动

```bash
# 方式一：源码运行
mvn spring-boot:run -pl spring-ai-rag-agent-manage-admin

# 方式二：打包后运行
mvn package
java -jar spring-ai-rag-agent-manage-admin/target/spring-ai-rag-agent-manage-admin-0.0.1-SNAPSHOT.jar
```

服务端口：**8088**（本机 8080 已被占用）。

## 接口

- `GET /api/hello` — 健康检查
- `POST /api/chat` — 对话示例，body：`{"message": "你好"}`（调用本地 `qwen3:8b`）

## 配置

```yaml
server:
  port: 8088

spring:
  ai:
    ollama:
      base-url: http://localhost:11434
      chat:
        options:
          model: "qwen3:8b"
```
