package com.caellab.aiplayer.bridge;

import com.caellab.aiplayer.config.AiConfig;
import com.caellab.aiplayer.memory.MemoryStore;
import com.caellab.aiplayer.tools.ToolRegistry;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketCloseStatus;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.util.AttributeKey;
import io.netty.util.CharsetUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 外部 Agent 通道。参考 XCE 的 bridge.js：
 *   连上 → welcome → hello(token) → tools → call/result。
 * 额外给一份普通 HTTP 接口（/tools、/call、/status），curl 和不会连 WebSocket 的客户端也能用。
 */
public final class BridgeServer {
    private static final Logger LOG = LoggerFactory.getLogger("aiplayer-bridge");
    private static final AttributeKey<Boolean> AUTHED = AttributeKey.valueOf("aiplayer.authed");
    /** 模组版本，由各版本入口从 fabric.mod.json 读出来传进来。 */
    private static String modVersion = "dev";

    private final Supplier<AiConfig> config;
    private final ToolRegistry tools;
    private final Supplier<String> worldState;
    private final Executor gameExecutor;
    private final BooleanSupplier busy;
    private final Function<String, CompletableFuture<String>> ask;
    /** 内置 AI 现在用的完整系统提示词，外部 Agent 可以从 /prompt 拿到同一份。 */
    private final Supplier<String> prompt;

    private final Set<Channel> clients = ConcurrentHashMap.newKeySet();
    private EventLoopGroup boss;
    private EventLoopGroup workers;
    private Channel serverChannel;
    private String token = "";

    public BridgeServer(Supplier<AiConfig> config, ToolRegistry tools, Supplier<String> worldState,
                        Executor gameExecutor, BooleanSupplier busy,
                        Function<String, CompletableFuture<String>> ask, Supplier<String> prompt) {
        this.config = config;
        this.tools = tools;
        this.worldState = worldState;
        this.gameExecutor = gameExecutor;
        this.busy = busy;
        this.ask = ask;
        this.prompt = prompt;
    }

    public synchronized void start() {
        if (serverChannel != null) {
            return;
        }
        AiConfig cfg = config.get();
        if (!cfg.bridge.enabled) {
            LOG.info("外部通道已关闭（config 里 bridge.enabled=false）");
            return;
        }
        token = cfg.ensureBridgeToken();
        boss = new NioEventLoopGroup(1, daemonFactory("aiplayer-bridge-boss"));
        workers = new NioEventLoopGroup(2, daemonFactory("aiplayer-bridge"));
        try {
            serverChannel = new ServerBootstrap()
                    .group(boss, workers)
                    .channel(NioServerSocketChannel.class)
                    .childOption(ChannelOption.TCP_NODELAY, true)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline().addLast(new HttpServerCodec());
                            ch.pipeline().addLast(new HttpObjectAggregator(1 << 20));
                            ch.pipeline().addLast(new WebSocketServerProtocolHandler("/ws", null, true, 1 << 20));
                            ch.pipeline().addLast(new Handler());
                        }
                    })
                    .bind(cfg.bridge.host, cfg.bridge.port)
                    .sync()
                    .channel();
            LOG.info("外部通道已启动：ws://{}:{}/ws  http://{}:{}/tools  http://{}:{}/mcp  token={}",
                    cfg.bridge.host, cfg.bridge.port, cfg.bridge.host, cfg.bridge.port,
                    cfg.bridge.host, cfg.bridge.port, token);
        } catch (Throwable t) {
            LOG.warn("外部通道启动失败：{}", rootMessage(t));
            stop();
        }
    }

    public synchronized void stop() {
        if (serverChannel != null) {
            try {
                serverChannel.close().syncUninterruptibly();
            } catch (Throwable ignored) {
            }
            serverChannel = null;
        }
        clients.clear();
        if (boss != null) {
            boss.shutdownGracefully(0, 2, TimeUnit.SECONDS);
            boss = null;
        }
        if (workers != null) {
            workers.shutdownGracefully(0, 2, TimeUnit.SECONDS);
            workers = null;
        }
    }

    public boolean isRunning() {
        return serverChannel != null && serverChannel.isActive();
    }

    public String address() {
        AiConfig cfg = config.get();
        return cfg.bridge.host + ":" + cfg.bridge.port;
    }

    public String token() {
        return token;
    }

    public static void setVersion(String version) {
        if (version != null && !version.isBlank()) {
            modVersion = version;
        }
    }

    public int clientCount() {
        return clients.size();
    }

    /** 外部客户端能看到聊天，方便 Agent 观察谁在说话。 */
    public void broadcastChat(String player, String text) {
        if (clients.isEmpty()) {
            return;
        }
        JsonObject data = new JsonObject();
        data.addProperty("player", player);
        data.addProperty("text", text);
        JsonObject event = new JsonObject();
        event.addProperty("type", "event");
        event.addProperty("event", "chat");
        event.add("data", data);
        String json = event.toString();
        for (Channel channel : clients) {
            if (Boolean.TRUE.equals(channel.attr(AUTHED).get()) && channel.isActive()) {
                channel.writeAndFlush(new TextWebSocketFrame(json));
            }
        }
    }

    private JsonObject toolsPayload() {
        AiConfig cfg = config.get();
        JsonObject json = new JsonObject();
        json.addProperty("type", "tools");
        json.addProperty("bot", cfg.botName);
        json.add("tools", tools.descriptors());
        json.addProperty("instructions", guideText());
        return json;
    }

    /** 外部 Agent 的操作说明：怎么连、有哪些接口、规矩是什么。 */
    private String guideText() {
        return """
                这是 Minecraft 服务器里假玩家「%s」的控制通道。坐标是原版世界坐标（x/y/z，y 是高度）。
                鉴权：token 从游戏内 /aiplayer bridge token 拿，放在 ?token= 或 Authorization: Bearer。
                只读（先看再动）：
                  GET  /prompt            完整系统提示词 + 工具清单 + 这份说明
                  GET  /status            当前状态（含任务、记忆摘要、世界状态）
                  GET  /memory            长期记忆索引（?scope=world|global，?name=<名字> 读单个文件）
                  GET  /tools             工具清单（JSON Schema）
                动作：
                  POST /call {"name":"...","args":{...}}     直接调用工具，返回结果文本
                  POST /ask  {"text":"..."}                  让内置模型自己理解并行动，等最终回复
                  POST /mcp  JSON-RPC 2.0（Streamable HTTP）  标准 MCP：tools/list、tools/call，另有 resources
                  WS   /ws   hello(token) → 收 tools → call
                规矩：
                  1. 先用只读工具 / 先看状态再动手，别凭想象填坐标。
                  2. 写操作会被「内置 AI 正在忙」挡住，等它这一轮结束再调。
                  3. 移动、挖掘、攻击要等动作执行完才返回，别重复调用同一个正在执行的动作。
                  4. 工具结果里 isError=true 表示这次没成功，换方法，不要原样重试。
                  5. 记忆分两级：world（跟着这个存档，地点/玩家/本世界经历）和 global（跨存档的性格与通用经验）。
                """.formatted(config.get().botName);
    }

    /** /prompt：和内置模型同一份系统提示词，外加工具、说明和当前状态。 */
    private JsonObject promptPayload() {
        JsonObject json = new JsonObject();
        json.addProperty("bot", config.get().botName);
        try {
            json.addProperty("system", prompt.get());
        } catch (Throwable t) {
            json.addProperty("system", "");
        }
        json.addProperty("guide", guideText());
        try {
            json.addProperty("state", worldState.get());
        } catch (Throwable t) {
            json.addProperty("state", "读不到：" + rootMessage(t));
        }
        json.add("tools", tools.descriptors());
        json.add("memory", memorySummary());
        JsonArray endpoints = new JsonArray();
        for (String endpoint : new String[]{
                "GET /prompt", "GET /status", "GET /memory", "GET /tools",
                "POST /call", "POST /ask", "POST /mcp", "WS /ws"}) {
            endpoints.add(endpoint);
        }
        json.add("endpoints", endpoints);
        return json;
    }

    private JsonObject memorySummary() {
        JsonObject json = new JsonObject();
        if (!MemoryStore.ready()) {
            json.addProperty("ready", false);
            return json;
        }
        json.addProperty("ready", true);
        MemoryStore store = MemoryStore.get();
        json.addProperty("hasWorld", store.hasWorld());
        json.addProperty("index", store.indexTextAll());
        json.addProperty("stats", store.stats());
        json.addProperty("read", "GET /memory?name=<名字>&scope=world|global");
        return json;
    }

    /** /memory：不带 name 返回索引和文件清单，带 name 返回单个记忆全文。 */
    private void handleMemory(Channel channel, QueryStringDecoder query) {
        if (!MemoryStore.ready()) {
            respond(channel, HttpResponseStatus.SERVICE_UNAVAILABLE, error("记忆系统还没初始化"));
            return;
        }
        MemoryStore store = MemoryStore.get();
        String scopeParam = param(query, "scope");
        String name = param(query, "name");
        if (!name.isBlank()) {
            if (scopeParam.isBlank()) {
                String text = store.readAny(name);
                if (text.startsWith("没有这个记忆") || text.startsWith("读不出来")) {
                    respond(channel, HttpResponseStatus.NOT_FOUND, error(text));
                    return;
                }
                JsonObject json = new JsonObject();
                json.addProperty("name", name);
                json.addProperty("scope", "auto");
                json.addProperty("text", text);
                respond(channel, HttpResponseStatus.OK, json);
                return;
            }
            MemoryStore.Scope scope = MemoryStore.Scope.parse(scopeParam, MemoryStore.Scope.WORLD);
            String text = store.read(scope, name);
            if (text.startsWith("没有这个记忆") || text.startsWith("读不出来")) {
                respond(channel, HttpResponseStatus.NOT_FOUND, error(text));
                return;
            }
            JsonObject json = new JsonObject();
            json.addProperty("name", name);
            json.addProperty("scope", scope == MemoryStore.Scope.WORLD ? "world" : "global");
            json.addProperty("text", text);
            respond(channel, HttpResponseStatus.OK, json);
            return;
        }

        JsonObject json = new JsonObject();
        json.addProperty("stats", store.stats());
        json.addProperty("index", scopeParam.isBlank() ? store.indexTextAll()
                : store.indexText(MemoryStore.Scope.parse(scopeParam, MemoryStore.Scope.WORLD)));
        JsonArray files = new JsonArray();
        java.util.List<MemoryStore.MemoryFile> list = scopeParam.isBlank() ? store.listAll()
                : store.list(MemoryStore.Scope.parse(scopeParam, MemoryStore.Scope.WORLD));
        for (MemoryStore.MemoryFile file : list) {
            JsonObject item = new JsonObject();
            item.addProperty("name", file.name());
            item.addProperty("description", file.description());
            item.addProperty("type", file.type());
            item.addProperty("chars", file.chars());
            files.add(item);
        }
        json.add("files", files);
        respond(channel, HttpResponseStatus.OK, json);
    }

    private static String param(QueryStringDecoder query, String key) {
        if (query == null || !query.parameters().containsKey(key) || query.parameters().get(key).isEmpty()) {
            return "";
        }
        return query.parameters().get(key).get(0);
    }

    private static java.util.concurrent.ThreadFactory daemonFactory(String name) {
        AtomicInteger counter = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, name + "-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    private final class Handler extends SimpleChannelInboundHandler<Object> {
        @Override
        protected void channelRead0(ChannelHandlerContext ctx, Object msg) {
            if (msg instanceof FullHttpRequest request) {
                handleHttp(ctx, request);
            } else if (msg instanceof TextWebSocketFrame frame) {
                handleWebSocket(ctx, frame.text());
            }
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) throws Exception {
            clients.add(ctx.channel());
            super.channelActive(ctx);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            clients.remove(ctx.channel());
            super.channelInactive(ctx);
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object event) throws Exception {
            if (event instanceof WebSocketServerProtocolHandler.HandshakeComplete) {
                JsonObject welcome = new JsonObject();
                welcome.addProperty("type", "welcome");
                welcome.addProperty("role", "aiplayer");
                welcome.addProperty("version", modVersion);
                welcome.addProperty("auth", true);
                sendWs(ctx.channel(), welcome);
            }
            super.userEventTriggered(ctx, event);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            LOG.warn("外部通道连接异常：{}", rootMessage(cause));
            ctx.close();
        }
    }

    // ------------------------------------------------------------------
    // HTTP
    // ------------------------------------------------------------------

    private void handleHttp(ChannelHandlerContext ctx, FullHttpRequest request) {
        Channel channel = ctx.channel();
        if (!request.decoderResult().isSuccess()) {
            respond(channel, HttpResponseStatus.BAD_REQUEST, error("请求无法解析"));
            return;
        }
        QueryStringDecoder query = new QueryStringDecoder(request.uri());
        String path = query.path();
        HttpMethod method = request.method();

        if (HttpMethod.OPTIONS.equals(method)) {
            respond(channel, HttpResponseStatus.NO_CONTENT, new JsonObject());
            return;
        }

        if (HttpMethod.GET.equals(method) && "/".equals(path)) {
            JsonObject json = new JsonObject();
            json.addProperty("name", "AI Player bridge");
            json.addProperty("websocket", "/ws");
            json.addProperty("prompt", "/prompt?token=...（完整系统提示词 + 工具 + 操作说明）");
            json.addProperty("memory", "/memory?token=...[&scope=world|global][&name=...]（长期记忆）");
            json.addProperty("status", "/status?token=...");
            json.addProperty("tools", "/tools?token=...");
            json.addProperty("call", "POST /call {token,name,args}");
            json.addProperty("ask", "POST /ask {token,text}");
            json.addProperty("mcp", "POST /mcp (JSON-RPC 2.0, Streamable HTTP)");
            respond(channel, HttpResponseStatus.OK, json);
            return;
        }

        if ("/mcp".equals(path)) {
            handleMcp(channel, request, query);
            return;
        }

        if (HttpMethod.GET.equals(method) && "/prompt".equals(path)) {
            if (!authorized(channel, request, query)) {
                respond(channel, HttpResponseStatus.UNAUTHORIZED, error("token 不对"));
                return;
            }
            respond(channel, HttpResponseStatus.OK, promptPayload());
            return;
        }

        if (HttpMethod.GET.equals(method) && "/memory".equals(path)) {
            if (!authorized(channel, request, query)) {
                respond(channel, HttpResponseStatus.UNAUTHORIZED, error("token 不对"));
                return;
            }
            handleMemory(channel, query);
            return;
        }

        if (HttpMethod.GET.equals(method) && "/tools".equals(path)) {
            if (!authorized(channel, request, query)) {
                respond(channel, HttpResponseStatus.UNAUTHORIZED, error("token 不对"));
                return;
            }
            respond(channel, HttpResponseStatus.OK, toolsPayload());
            return;
        }

        if (HttpMethod.GET.equals(method) && "/status".equals(path)) {
            if (!authorized(channel, request, query)) {
                respond(channel, HttpResponseStatus.UNAUTHORIZED, error("token 不对"));
                return;
            }
            gameExecutor.execute(() -> {
                JsonObject json = new JsonObject();
                json.addProperty("running", isRunning());
                json.addProperty("bot", config.get().botName);
                json.addProperty("busy", busy.getAsBoolean());
                json.addProperty("clients", clientCount());
                json.addProperty("prompt", "/prompt");
                json.addProperty("memory", "/memory");
                json.addProperty("tools", "/tools");
                try {
                    json.addProperty("world", worldState.get());
                } catch (Throwable t) {
                    json.addProperty("world", "读不到：" + rootMessage(t));
                }
                json.add("memorySummary", memorySummary());
                respond(channel, HttpResponseStatus.OK, json);
            });
            return;
        }

        if (HttpMethod.POST.equals(method) && "/ask".equals(path)) {
            handleAsk(channel, request, query);
            return;
        }

        if (HttpMethod.POST.equals(method) && "/call".equals(path)) {
            JsonObject body;
            try {
                JsonElement parsed = JsonParser.parseString(request.content().toString(CharsetUtil.UTF_8));
                body = parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
            } catch (RuntimeException e) {
                body = null;
            }
            if (body == null) {
                respond(channel, HttpResponseStatus.BAD_REQUEST, error("请求体要是 JSON 对象"));
                return;
            }
            String provided = body.has("token") ? body.get("token").getAsString() : queryToken(request, query);
            if (!tokenMatches(provided)) {
                respond(channel, HttpResponseStatus.UNAUTHORIZED, error("token 不对"));
                return;
            }
            String name = body.has("name") ? body.get("name").getAsString() : "";
            JsonObject args = body.has("args") && body.get("args").isJsonObject()
                    ? body.getAsJsonObject("args")
                    : new JsonObject();
            callTool(channel, name, args, null, false);
            return;
        }

        respond(channel, HttpResponseStatus.NOT_FOUND, error("没有这个接口"));
    }

    /** 让内置 AI 像玩家说话一样处理一句话，等它最终回复后返回。 */
    private void handleAsk(Channel channel, FullHttpRequest request, QueryStringDecoder query) {
        JsonObject body;
        try {
            JsonElement parsed = JsonParser.parseString(request.content().toString(CharsetUtil.UTF_8));
            body = parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (RuntimeException e) {
            body = null;
        }
        if (body == null) {
            respond(channel, HttpResponseStatus.BAD_REQUEST, error("请求体要是 JSON 对象"));
            return;
        }
        String provided = body.has("token") ? body.get("token").getAsString() : queryToken(request, query);
        if (!tokenMatches(provided)) {
            respond(channel, HttpResponseStatus.UNAUTHORIZED, error("token 不对"));
            return;
        }
        String text = body.has("text") ? body.get("text").getAsString() : "";
        if (text.isBlank()) {
            respond(channel, HttpResponseStatus.BAD_REQUEST, error("text 不能为空"));
            return;
        }
        CompletableFuture<String> future;
        try {
            future = ask.apply(text);
        } catch (Throwable t) {
            future = CompletableFuture.failedFuture(t);
        }
        future.orTimeout(180, TimeUnit.SECONDS).whenComplete((reply, failure) -> {
            JsonObject json = new JsonObject();
            json.addProperty("reply", failure != null ? "AI 处理失败：" + rootMessage(failure) : reply);
            json.addProperty("isError", failure != null);
            respond(channel, HttpResponseStatus.OK, json);
        });
    }

    // ------------------------------------------------------------------
    // MCP（Streamable HTTP / JSON-RPC 2.0）
    // ------------------------------------------------------------------

    private void handleMcp(Channel channel, FullHttpRequest request, QueryStringDecoder query) {
        if (!authorized(channel, request, query)) {
            respond(channel, HttpResponseStatus.UNAUTHORIZED, error("token 不对"));
            return;
        }
        if (!HttpMethod.POST.equals(request.method())) {
            respond(channel, HttpResponseStatus.METHOD_NOT_ALLOWED,
                    error("MCP 端点是 POST JSON-RPC；不支持服务端主动推送流"));
            return;
        }
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(request.content().toString(CharsetUtil.UTF_8));
        } catch (RuntimeException e) {
            respondMcp(channel, request, rpcError(null, -32700, "请求体不是合法 JSON"));
            return;
        }

        if (parsed.isJsonArray()) {
            List<CompletableFuture<JsonObject>> futures = new ArrayList<>();
            for (JsonElement element : parsed.getAsJsonArray()) {
                if (element.isJsonObject()) {
                    futures.add(handleMcpRequest(element.getAsJsonObject()));
                }
            }
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).whenComplete((ignored, error) -> {
                JsonArray responses = new JsonArray();
                for (CompletableFuture<JsonObject> future : futures) {
                    JsonObject response = future.getNow(null);
                    if (response != null) {
                        responses.add(response);
                    }
                }
                if (responses.isEmpty()) {
                    respondEmpty(channel, HttpResponseStatus.ACCEPTED);
                } else {
                    respondMcp(channel, request, responses);
                }
            });
            return;
        }

        if (!parsed.isJsonObject()) {
            respondMcp(channel, request, rpcError(null, -32600, "要 JSON-RPC 对象或数组"));
            return;
        }
        handleMcpRequest(parsed.getAsJsonObject()).whenComplete((response, error) -> {
            if (response == null) {
                respondEmpty(channel, HttpResponseStatus.ACCEPTED);
            } else {
                respondMcp(channel, request, response);
            }
        });
    }

    /** 返回 null 表示这是 notification，不需要回包。 */
    private CompletableFuture<JsonObject> handleMcpRequest(JsonObject request) {
        JsonElement id = request.get("id");
        String method = request.has("method") ? request.get("method").getAsString() : "";
        JsonObject params = request.has("params") && request.get("params").isJsonObject()
                ? request.getAsJsonObject("params")
                : new JsonObject();
        if (id == null || id.isJsonNull()) {
            return CompletableFuture.completedFuture(null);
        }
        return switch (method) {
            case "initialize" -> CompletableFuture.completedFuture(rpcResult(id, initializeResult(params)));
            case "ping" -> CompletableFuture.completedFuture(rpcResult(id, new JsonObject()));
            case "tools/list" -> CompletableFuture.completedFuture(rpcResult(id, mcpTools()));
            case "tools/call" -> mcpCall(id, params);
            case "resources/list" -> CompletableFuture.completedFuture(rpcResult(id, mcpResources()));
            case "resources/read" -> CompletableFuture.completedFuture(mcpReadResource(id, params));
            default -> CompletableFuture.completedFuture(rpcError(id, -32601, "没有这个方法：" + method));
        };
    }

    private JsonObject initializeResult(JsonObject params) {
        JsonObject result = new JsonObject();
        String version = params.has("protocolVersion") ? params.get("protocolVersion").getAsString() : "2024-11-05";
        result.addProperty("protocolVersion", version);
        JsonObject capabilities = new JsonObject();
        JsonObject toolsCapability = new JsonObject();
        toolsCapability.addProperty("listChanged", false);
        capabilities.add("tools", toolsCapability);
        JsonObject resourcesCapability = new JsonObject();
        resourcesCapability.addProperty("subscribe", false);
        resourcesCapability.addProperty("listChanged", false);
        capabilities.add("resources", resourcesCapability);
        result.add("capabilities", capabilities);
        JsonObject serverInfo = new JsonObject();
        serverInfo.addProperty("name", "aiplayer");
        serverInfo.addProperty("version", modVersion);
        result.add("serverInfo", serverInfo);
        result.addProperty("instructions", guideText()
                + "\n另外可以用 resources/list、resources/read 直接读 prompt://system、state://current、"
                + "memory://global/index、memory://world/index 和 memory://<scope>/<名字>。");
        return result;
    }

    /** MCP 资源：完整提示词、当前状态、两级记忆索引和每个记忆文件。 */
    private JsonObject mcpResources() {
        JsonArray array = new JsonArray();
        array.add(resource("prompt://system", "system-prompt", "内置 AI 现在用的完整系统提示词"));
        array.add(resource("state://current", "current-state", "当前世界状态、任务和最近事件"));
        if (MemoryStore.ready()) {
            MemoryStore store = MemoryStore.get();
            array.add(resource("memory://global/index", "memory-global-index", "全局记忆索引"));
            for (MemoryStore.MemoryFile file : store.list(MemoryStore.Scope.GLOBAL)) {
                if (array.size() >= 80) {
                    break;
                }
                array.add(resource("memory://global/" + file.name(), file.name(),
                        "全局记忆：" + file.description()));
            }
            if (store.hasWorld()) {
                array.add(resource("memory://world/index", "memory-world-index", "本世界记忆索引"));
                for (MemoryStore.MemoryFile file : store.list(MemoryStore.Scope.WORLD)) {
                    if (array.size() >= 80) {
                        break;
                    }
                    array.add(resource("memory://world/" + file.name(), file.name(),
                            "本世界记忆：" + file.description()));
                }
            }
        }
        JsonObject result = new JsonObject();
        result.add("resources", array);
        return result;
    }

    private static JsonObject resource(String uri, String name, String description) {
        JsonObject item = new JsonObject();
        item.addProperty("uri", uri);
        item.addProperty("name", name);
        item.addProperty("description", description);
        item.addProperty("mimeType", "text/markdown");
        return item;
    }

    private JsonObject mcpReadResource(JsonElement id, JsonObject params) {
        String uri = params.has("uri") ? params.get("uri").getAsString() : "";
        String text;
        if ("prompt://system".equals(uri)) {
            try {
                text = prompt.get();
            } catch (Throwable t) {
                text = "读不到：" + rootMessage(t);
            }
        } else if ("state://current".equals(uri)) {
            try {
                text = worldState.get();
            } catch (Throwable t) {
                text = "读不到：" + rootMessage(t);
            }
        } else if (uri.startsWith("memory://")) {
            if (!MemoryStore.ready()) {
                return rpcError(id, -32603, "记忆系统还没初始化");
            }
            String rest = uri.substring("memory://".length());
            MemoryStore store = MemoryStore.get();
            if ("global/index".equals(rest) || "global".equals(rest)) {
                text = store.indexText(MemoryStore.Scope.GLOBAL);
            } else if ("world/index".equals(rest) || "world".equals(rest)) {
                text = store.indexText(MemoryStore.Scope.WORLD);
            } else {
                int slash = rest.indexOf('/');
                String scopeName = slash < 0 ? "world" : rest.substring(0, slash);
                String name = slash < 0 ? rest : rest.substring(slash + 1);
                MemoryStore.Scope scope = MemoryStore.Scope.parse(scopeName, MemoryStore.Scope.WORLD);
                text = store.read(scope, name);
                if (text.startsWith("没有这个记忆")) {
                    return rpcError(id, -32602, text);
                }
            }
        } else {
            return rpcError(id, -32602, "没有这个资源：" + uri);
        }
        JsonObject content = new JsonObject();
        content.addProperty("uri", uri);
        content.addProperty("mimeType", "text/markdown");
        content.addProperty("text", text == null ? "" : text);
        JsonArray contents = new JsonArray();
        contents.add(content);
        JsonObject result = new JsonObject();
        result.add("contents", contents);
        return rpcResult(id, result);
    }

    private JsonObject mcpTools() {
        JsonArray array = new JsonArray();
        for (JsonElement element : tools.descriptors()) {
            if (!element.isJsonObject()) continue;
            JsonObject descriptor = element.getAsJsonObject();
            JsonObject tool = new JsonObject();
            tool.addProperty("name", descriptor.get("name").getAsString());
            tool.addProperty("description", descriptor.get("description").getAsString());
            tool.add("inputSchema", descriptor.get("inputSchema"));
            boolean readOnly = descriptor.has("readOnly") && descriptor.get("readOnly").getAsBoolean();
            JsonObject annotations = new JsonObject();
            annotations.addProperty("readOnlyHint", readOnly);
            annotations.addProperty("destructiveHint", !readOnly);
            annotations.addProperty("openWorldHint", true);
            tool.add("annotations", annotations);
            array.add(tool);
        }
        JsonObject result = new JsonObject();
        result.add("tools", array);
        return result;
    }

    private CompletableFuture<JsonObject> mcpCall(JsonElement id, JsonObject params) {
        String name = params.has("name") ? params.get("name").getAsString() : "";
        JsonObject args = params.has("arguments") && params.get("arguments").isJsonObject()
                ? params.getAsJsonObject("arguments")
                : new JsonObject();
        if (busy.getAsBoolean() && !tools.isReadOnly(name)) {
            return CompletableFuture.completedFuture(rpcResult(id, toolResult(
                    "内置 AI 正在执行一轮，等它结束再调用写操作（只读工具不受影响）", true)));
        }
        CompletableFuture<JsonObject> out = new CompletableFuture<>();
        try {
            gameExecutor.execute(() -> {
                CompletableFuture<String> future;
                try {
                    future = tools.call(name, args);
                } catch (Throwable t) {
                    out.complete(rpcResult(id, toolResult("工具没跑起来：" + rootMessage(t), true)));
                    return;
                }
                future.orTimeout(120, TimeUnit.SECONDS).whenComplete((result, error) ->
                        out.complete(rpcResult(id, toolResult(
                                error != null ? "工具执行失败：" + rootMessage(error) : (result == null ? "" : result),
                                error != null))));
            });
        } catch (Throwable t) {
            out.complete(rpcResult(id, toolResult("工具执行异常：" + rootMessage(t), true)));
        }
        return out;
    }

    private static JsonObject rpcResult(JsonElement id, JsonObject result) {
        JsonObject json = new JsonObject();
        json.addProperty("jsonrpc", "2.0");
        if (id != null) {
            json.add("id", id);
        }
        json.add("result", result);
        return json;
    }

    private static JsonObject rpcError(JsonElement id, int code, String message) {
        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        error.addProperty("message", message);
        JsonObject json = new JsonObject();
        json.addProperty("jsonrpc", "2.0");
        json.add("id", id == null ? com.google.gson.JsonNull.INSTANCE : id);
        json.add("error", error);
        return json;
    }

    private static JsonObject toolResult(String text, boolean isError) {
        JsonObject content = new JsonObject();
        content.addProperty("type", "text");
        content.addProperty("text", text);
        JsonArray array = new JsonArray();
        array.add(content);
        JsonObject result = new JsonObject();
        result.add("content", array);
        result.addProperty("isError", isError);
        return result;
    }

    private void respondMcp(Channel channel, FullHttpRequest request, JsonElement json) {
        String accept = request.headers().get(HttpHeaderNames.ACCEPT, "");
        if (accept.contains("text/event-stream") && !accept.contains("application/json")) {
            byte[] bytes = ("event: message\ndata: " + json + "\n\n").getBytes(StandardCharsets.UTF_8);
            FullHttpResponse response = new DefaultFullHttpResponse(
                    io.netty.handler.codec.http.HttpVersion.HTTP_1_1,
                    HttpResponseStatus.OK,
                    io.netty.buffer.Unpooled.wrappedBuffer(bytes));
            response.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/event-stream; charset=utf-8");
            response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, bytes.length);
            response.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-cache");
            response.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN, "*");
            response.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_HEADERS, "content-type, authorization, mcp-session-id");
            response.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_METHODS, "GET, POST, OPTIONS");
            HttpUtil.setKeepAlive(response, false);
            response.headers().set(HttpHeaderNames.CONNECTION, "close");
            channel.writeAndFlush(response);
            return;
        }
        respond(channel, HttpResponseStatus.OK, json);
    }


    private void callTool(Channel channel, String name, JsonObject args, String requestId, boolean websocket) {
        if (busy.getAsBoolean() && !tools.isReadOnly(name)) {
            respondCall(channel, requestId, websocket,
                    "内置 AI 正在执行一轮，等它结束再调用写操作（只读工具不受影响）", true);
            return;
        }
        gameExecutor.execute(() -> {
            CompletableFuture<String> future;
            try {
                future = tools.call(name, args);
            } catch (Throwable t) {
                respondCall(channel, requestId, websocket, "工具没跑起来：" + rootMessage(t), true);
                return;
            }
            future.orTimeout(120, TimeUnit.SECONDS).whenComplete((result, error) ->
                    respondCall(channel, requestId, websocket,
                            error != null ? "工具执行失败：" + rootMessage(error) : (result == null ? "" : result),
                            error != null));
        });
    }

    private void respondCall(Channel channel, String requestId, boolean websocket, String content, boolean isError) {
        if (channel == null || !channel.isActive()) {
            return;
        }
        JsonObject json = new JsonObject();
        if (websocket && requestId != null) {
            json.addProperty("type", "result");
            json.addProperty("id", requestId);
        }
        json.addProperty("content", content);
        json.addProperty("isError", isError);
        if (websocket) {
            channel.writeAndFlush(new TextWebSocketFrame(json.toString()));
        } else {
            respond(channel, HttpResponseStatus.OK, json);
        }
    }

    // ------------------------------------------------------------------
    // WebSocket
    // ------------------------------------------------------------------

    private void handleWebSocket(ChannelHandlerContext ctx, String raw) {
        Channel channel = ctx.channel();
        JsonObject message;
        try {
            JsonElement parsed = JsonParser.parseString(raw);
            message = parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (RuntimeException e) {
            message = null;
        }
        if (message == null) {
            sendWs(channel, errorJson("消息要是 JSON 对象"));
            return;
        }
        String type = message.has("type") ? message.get("type").getAsString() : "";

        if ("hello".equals(type)) {
            String provided = message.has("token") ? message.get("token").getAsString() : "";
            if (!tokenMatches(provided)) {
                sendWs(channel, errorJson("token 不对"));
                channel.close();
                return;
            }
            channel.attr(AUTHED).set(true);
            sendWs(channel, toolsPayload());
            return;
        }

        if (!Boolean.TRUE.equals(channel.attr(AUTHED).get())) {
            sendWs(channel, errorJson("先发 hello 并带上 token"));
            return;
        }

        if ("list".equals(type)) {
            sendWs(channel, toolsPayload());
            return;
        }

        if ("call".equals(type)) {
            String id = message.has("id") ? message.get("id").getAsString() : null;
            String name = message.has("name") ? message.get("name").getAsString() : "";
            JsonObject args = message.has("args") && message.get("args").isJsonObject()
                    ? message.getAsJsonObject("args")
                    : new JsonObject();
            callTool(channel, name, args, id, true);
            return;
        }

        sendWs(channel, errorJson("不认识的 type：" + type));
    }

    private void sendWs(Channel channel, JsonObject json) {
        if (channel.isActive()) {
            channel.writeAndFlush(new TextWebSocketFrame(json.toString()));
        }
    }

    // ------------------------------------------------------------------

    private void respond(Channel channel, HttpResponseStatus status, JsonElement json) {
        byte[] bytes = json.toString().getBytes(StandardCharsets.UTF_8);
        FullHttpResponse response = new DefaultFullHttpResponse(
                io.netty.handler.codec.http.HttpVersion.HTTP_1_1,
                status,
                io.netty.buffer.Unpooled.wrappedBuffer(bytes));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json; charset=utf-8");
        response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, bytes.length);
        response.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN, "*");
        response.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_HEADERS, "content-type, authorization");
        response.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_METHODS, "GET, POST, OPTIONS");
        HttpUtil.setKeepAlive(response, false);
        response.headers().set(HttpHeaderNames.CONNECTION, "close");
        channel.writeAndFlush(response);
    }

    private void respondEmpty(Channel channel, HttpResponseStatus status) {
        FullHttpResponse response = new DefaultFullHttpResponse(
                io.netty.handler.codec.http.HttpVersion.HTTP_1_1,
                status,
                io.netty.buffer.Unpooled.EMPTY_BUFFER);
        response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, 0);
        response.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN, "*");
        HttpUtil.setKeepAlive(response, false);
        response.headers().set(HttpHeaderNames.CONNECTION, "close");
        channel.writeAndFlush(response);
    }

    private boolean authorized(Channel channel, FullHttpRequest request, QueryStringDecoder query) {
        String provided = queryToken(request, query);
        boolean ok = tokenMatches(provided);
        if (ok) {
            channel.attr(AUTHED).set(true);
        }
        return ok;
    }

    private static String queryToken(FullHttpRequest request, QueryStringDecoder query) {
        String header = request.headers().get(HttpHeaderNames.AUTHORIZATION);
        if (header != null && header.startsWith("Bearer ")) {
            return header.substring("Bearer ".length()).trim();
        }
        if (query.parameters().containsKey("token")) {
            return query.parameters().get("token").get(0);
        }
        return "";
    }

    private boolean tokenMatches(String provided) {
        if (token == null || token.isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8),
                (provided == null ? "" : provided).getBytes(StandardCharsets.UTF_8));
    }

    private static JsonObject error(String message) {
        JsonObject json = new JsonObject();
        json.addProperty("error", message);
        return json;
    }

    private static JsonObject errorJson(String message) {
        JsonObject json = new JsonObject();
        json.addProperty("type", "error");
        json.addProperty("message", message);
        return json;
    }

    private static String rootMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.isBlank() ? current.getClass().getSimpleName() : message;
    }
}
