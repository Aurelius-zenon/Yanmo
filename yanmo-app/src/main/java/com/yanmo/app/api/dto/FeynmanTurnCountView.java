package com.yanmo.app.api.dto;

/**
 * 落轮结果：{@code {turnCount}}。
 *
 * <p>只回轮数、不回整段会话：调用方是后台任务，
 * 它只需要一个「现在第几轮」的信号用于日志与自愈判断。</p>
 */
public record FeynmanTurnCountView(int turnCount) {
}
