package io.relaydesk.domain;

public enum Channel {
    SMS(991, 993, "短信网关暂时繁忙", "手机号码已停用"),
    EMAIL(992, 991, "邮件服务器暂时拒收", "邮箱地址不存在"),
    RCS(993, 992, "RCS 服务暂时不可用", "终端不支持 RCS");

    private final int temporaryExample;
    private final int persistentExample;
    private final String temporaryFailure;
    private final String persistentFailure;

    Channel(int temporaryExample, int persistentExample, String temporaryFailure, String persistentFailure) {
        this.temporaryExample = temporaryExample;
        this.persistentExample = persistentExample;
        this.temporaryFailure = temporaryFailure;
        this.persistentFailure = persistentFailure;
    }

    /** Three comparison recipients vary by channel. Existing suffix-based scenarios keep their outcomes. */
    String failureReason(int recipientNumber, boolean retry) {
        if (recipientNumber == persistentExample || recipientNumber % 20 == 0) return persistentFailure;
        if (!retry && (recipientNumber == temporaryExample || recipientNumber % 10 == 0)) return temporaryFailure;
        return null;
    }
}
