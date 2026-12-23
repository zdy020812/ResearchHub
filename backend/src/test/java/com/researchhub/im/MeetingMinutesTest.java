package com.researchhub.im;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

/** 历史转写及模型总结都经过同一个简体转换入口，验证繁体语句及技术名词不会漏转。 */
class MeetingMinutesTest {

  @Test
  void convertsTraditionalMeetingTextToSimplifiedChinese() {
    assertEquals(
      "你在搞什么飞机？可是你在干嘛？为什么呢？",
      MeetingMinutes.simplified("你在搞什麼飛機？可是你在幹嘛？為什麼呢？")
    );
    assertEquals(
      "会议总结：检查 GPU、数据和 AI 模型。",
      MeetingMinutes.simplified("會議總結：檢查 GPU、數據和 AI 模型。")
    );
    assertEquals("已经是简体中文。", MeetingMinutes.simplified("已经是简体中文。"));
    assertNull(MeetingMinutes.simplified(null));
  }
}
