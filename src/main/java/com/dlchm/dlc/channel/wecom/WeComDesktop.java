package com.dlchm.dlc.channel.wecom;

import com.dlchm.dlc.agent.CodingAgent;
import com.dlchm.dlc.agent.StreamEvent;
import com.dlchm.dlc.cli.DesktopRequest;
import com.dlchm.dlc.computer.ComputerTurn;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Properties;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

/** A single private sender, bound locally to one bot. Never type incoming text into a shell. */
final class WeComDesktop {
    interface Reply { void send(String reqId, String streamId, String text, boolean finished); }
    interface Factory { ComputerTurn open(String prompt) throws Exception; }
    private final String owner;
    private final CodingAgent agent;
    private final Reply reply;
    private final Factory factory;
    private final LinkedHashSet<String> seen = new LinkedHashSet<>();
    private Active active;
    private String previous;

    static WeComDesktop local(String bot, CodingAgent agent, Reply reply) {
        Path file = Path.of(System.getProperty("user.home"), ".dlc", "wecom-desktop.properties");
        String owner = "";
        if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            Properties p = new Properties();
            try (var in = Files.newBufferedReader(file)) {
                p.load(in);
                if (bot != null && !bot.isBlank() && bot.equals(p.getProperty("bot-id")))
                    owner = p.getProperty("owner", "").strip();
            } catch (Exception ignored) { /* No verified binding, no remote desktop. */ }
        }
        return new WeComDesktop(owner, agent, reply, prompt -> {
            if (System.console() == null || System.getenv("SSH_CONNECTION") != null || System.getenv("SSH_TTY") != null)
                throw new IllegalStateException("请在本机 Terminal 启动 Polar。");
            URI uri = URI.create(agent.currentModel().getOptions().getBaseUrl());
            if (uri.getHost() == null || uri.getScheme() == null) throw new IllegalStateException("模型服务地址无效");
            String origin = uri.getScheme() + "://" + uri.getHost() + (uri.getPort() < 0 ? "" : ":" + uri.getPort());
            return ComputerTurn.startWeCom(origin, prompt);
        });
    }

    WeComDesktop(String owner, CodingAgent agent, Reply reply, Factory factory) {
        this.owner = owner;
        this.agent = agent;
        this.reply = reply;
        this.factory = factory;
    }

    boolean enabled() { return !owner.isBlank() && !"unknown".equals(owner); }

    synchronized boolean handle(JsonNode body, String req, String text, Runnable stopOrdinary) {
        String sender = body.path("from").path("userid").asText("");
        boolean explicit = text.equals("/computer") || text.startsWith("/computer ");
        boolean direct = "single".equals(body.path("chattype").asText());
        if (!enabled()) {
            if (!explicit && !DesktopRequest.suggests(text, false)) return false;
            respond(req, "本机尚未绑定企微桌面账号，请在本机配置后使用。");
            return true;
        }
        if (!direct || !owner.equals(sender) || req.isBlank()) return true;
        String id = body.path("msgid").asText("");
        if (!seen.add(id.isBlank() ? req : id)) return true;
        if (seen.size() > 512) seen.remove(seen.iterator().next());
        if (text.matches("(?i)^(你)?(先)?(停止|停下|停|暂停|取消|/stop|stop)(吧|任务|执行|操作)?([。！!，, ].*)?$")) {
            cancel();
            stopOrdinary.run();
            respond(req, "已停止，不再继续操作。已经执行的动作不会撤回。");
            return true;
        }
        if (active != null) {
            active.updates.add(text);
            respond(req, "已收到补充指令，当前任务会按最新要求调整。");
            return true;
        }
        String last = previous;
        previous = null;
        if (!explicit && !DesktopRequest.suggests(text, last != null)) return false;
        String task = explicit ? text.substring(9).strip() : text;
        if (task.isBlank()) {
            respond(req, "请指定要操作的应用和任务，例如：查看飞书里小明的最新消息。");
            return true;
        }
        stopOrdinary.run();
        String prompt = DesktopRequest.prompt(task, last);
        Active run = new Active(req);
        active = run;
        reply.send(req, run.stream, "正在使用本机 Polar 查看目标应用…", false);
        run.job.update(Flux.defer(() -> {
            try {
                ComputerTurn turn = factory.open(prompt);
                run.turn = turn;
                if (run.cancelled.get()) { turn.close(); return Flux.<StreamEvent>empty(); }
                System.out.println("\n[企微] 已启动本机桌面任务，双击 Esc 可停止。");
                return agent.streamInteractive(turn, prompt, run.updates);
            } catch (Exception | LinkageError e) {
                return Flux.<StreamEvent>error(e);
            }
        }).subscribeOn(Schedulers.boundedElastic())
          .filter(e -> e.type() == StreamEvent.Type.TOKEN)
          .map(StreamEvent::data)
          .buffer(java.time.Duration.ofMillis(800))
          .filter(batch -> !batch.isEmpty())
          .doFinally(signal -> run.close())
          .subscribe(batch -> append(run, String.join("", batch)),
                  error -> finish(run, error), () -> finish(run, null)));
        return true;
    }

    private synchronized void append(Active run, String text) {
        if (active != run) return;
        run.answer.append(text);
        reply.send(run.req, run.stream, run.answer.toString(), false);
    }

    private synchronized void finish(Active run, Throwable error) {
        if (active != run) return;
        String status = "";
        if (run.turn != null) {
            previous = run.turn.handoff();
            if (previous != null && previous.isBlank()) previous = null;
            if (run.turn.stopped()) status = "桌面控制已停止。" + run.turn.stopReason();
        }
        if (error != null) status = "桌面任务失败。" + (error instanceof IllegalStateException
                ? error.getMessage() : error.getClass().getSimpleName());
        String result = (run.answer + "\n" + status).strip();
        active = null;
        reply.send(run.req, run.stream, result.isBlank() ? "未能确认任务结果，请检查本机 Polar。" : result, true);
        System.out.println("\n[企微] 桌面任务结束。");
    }

    synchronized void cancel() {
        Active run = active;
        active = null;
        previous = null;
        if (run == null) return;
        run.cancelled.set(true);
        if (run.turn != null) run.turn.stop();
        run.job.dispose();
        reply.send(run.req, run.stream, "本轮已停止。", true);
    }

    private void respond(String req, String text) { reply.send(req, WeComApiClient.uuid(), text, true); }

    private static final class Active {
        final String req;
        final String stream = WeComApiClient.uuid();
        final Disposable.Swap job = Disposables.swap();
        final ConcurrentLinkedQueue<String> updates = new ConcurrentLinkedQueue<>();
        final AtomicBoolean cancelled = new AtomicBoolean();
        final StringBuilder answer = new StringBuilder();
        volatile ComputerTurn turn;
        Active(String req) { this.req = req; }
        void close() {
            if (turn != null) Schedulers.boundedElastic().schedule(turn::close);
        }
    }
}
