package com.lexguard.server.qa;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Spring AI 1.1 自定义 StreamAdvisor：
 * 1) 32K Token 预算优先级截断（硬控消息总长度，优先保 System 与最新用户提问，历史对话超限自动裁剪）；
 * 2) 法律定性/量裁/处罚场景响应流末尾自动追加免责声明。
 */
@Component
public class BudgetAndDisclaimerAdvisor implements StreamAdvisor {

    private static final int MAX_PROMPT_CHARS = 48_000;
    private static final Pattern LEGAL_ADVICE_PATTERN = Pattern.compile("处罚|拘留|罚款|判刑|量刑|定性|违法|犯罪|罪名|法条|治安管理|刑法");
    private static final String DISCLAIMER = "\n\n> **合规提示**：以上分析由 LexGuard AI 结合现行法条与案卷辅助生成，仅供办案民警参考，不作为法定裁判依据。";

    @Override
    @NonNull
    public Flux<ChatClientResponse> adviseStream(@NonNull ChatClientRequest request, @NonNull StreamAdvisorChain chain) {
        Prompt original = request.prompt();
        Prompt budgeted = enforceBudget(original);
        ChatClientRequest updated = request.mutate().prompt(budgeted).build();

        String userQuery = extractLastUserText(budgeted);
        AtomicBoolean needDisclaimer = new AtomicBoolean(LEGAL_ADVICE_PATTERN.matcher(userQuery).find());

        return chain.nextStream(updated)
                .doOnNext(resp -> {
                    if (!needDisclaimer.get() && resp.chatResponse() != null) {
                        Generation result = resp.chatResponse().getResult();
                        String chunk = result.getOutput().getText();
                        if (chunk != null && LEGAL_ADVICE_PATTERN.matcher(chunk).find()) {
                            needDisclaimer.set(true);
                        }
                    }
                })
                .concatWith(Flux.defer(() -> {
                    if (!needDisclaimer.get()) {
                        return Flux.empty();
                    }
                    ChatResponse disclaimerResp = new ChatResponse(List.of(new Generation(new AssistantMessage(DISCLAIMER))));
                    return Flux.just(new ChatClientResponse(disclaimerResp, request.context()));
                }));
    }

    private Prompt enforceBudget(Prompt prompt) {
        List<Message> msgs = prompt.getInstructions();
        if (msgs.isEmpty()) {
            return prompt;
        }
        int totalChars = msgs.stream().mapToInt(m -> m.getText().length()).sum();
        if (totalChars <= MAX_PROMPT_CHARS) {
            return prompt;
        }
        // 优先保留 System 消息和最后一条 User 消息，从最早的历史消息开始裁剪
        List<Message> kept = new ArrayList<>();
        Message lastMsg = msgs.getLast();
        int used = lastMsg.getText().length();
        for (Message m : msgs) {
            if (m instanceof SystemMessage) {
                kept.add(m);
                used += m.getText().length();
            }
        }
        List<Message> history = new ArrayList<>();
        for (int i = msgs.size() - 2; i >= 0; i--) {
            Message m = msgs.get(i);
            if (m instanceof SystemMessage) {
                continue;
            }
            int len = m.getText().length();
            if (used + len <= MAX_PROMPT_CHARS) {
                history.addFirst(m);
                used += len;
            }
        }
        kept.addAll(history);
        kept.add(lastMsg);
        return new Prompt(kept, prompt.getOptions());
    }

    private String extractLastUserText(Prompt prompt) {
        List<Message> msgs = prompt.getInstructions();
        for (int i = msgs.size() - 1; i >= 0; i--) {
            if (msgs.get(i) instanceof UserMessage u) {
                return u.getText();
            }
        }
        return "";
    }

    @Override
    @NonNull
    public String getName() {
        return "BudgetAndDisclaimerAdvisor";
    }

    @Override
    public int getOrder() {
        return 100;
    }
}
