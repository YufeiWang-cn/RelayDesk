package io.relaydesk;

import io.relaydesk.domain.Channel;
import io.relaydesk.domain.Template;
import java.util.List;

final class TemplateCatalog {
    private TemplateCatalog() {}

    static final Template EVENT_V1 = new Template("event", "活动报名确认", Channel.SMS,
            "报名成功。活动开始前半小时开放签到，请提前准备好电子入场券。");
    static final Template SURVEY_V1 = new Template("survey", "体验反馈邀请", Channel.RCS,
            "感谢参与本次体验。请选择评价卡片中的选项，分享你的使用感受。");

    static final List<Template> ALL = List.of(
            new Template("arrival", "包裹到站提醒", Channel.SMS,
                    "你的包裹已送达自提点。请在开放时间内凭取件码领取。"),
            new Template("weekly", "每周精选周报", Channel.EMAIL,
                    "本周精选已更新。打开工作台，查看你关注的专题与下周活动日历。"),
            new Template("exhibition", "展览预约邀请", Channel.RCS,
                    "周末影像展开放预约。点击预约卡片，选择适合你的观展时段。"),
            withDate(EVENT_V1, Template.EVENT_DATE),
            new Template("welcome", "新成员欢迎信", Channel.EMAIL,
                    "欢迎加入社区！请从新手指南开始，了解如何创建第一个收藏夹。"),
            withDate(SURVEY_V1, Template.DEADLINE));

    private static Template withDate(Template base, Template.DateVariable field) {
        return new Template(base.id(), base.name(), base.channel(), base.content(), 2, field);
    }

    static Template require(String id) {
        return ALL.stream().filter(t -> t.id().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("请选择有效的消息模板"));
    }
}
