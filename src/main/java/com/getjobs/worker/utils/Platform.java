package com.getjobs.worker.utils;

import lombok.Getter;

/**
 */
@Getter
public enum Platform {
    ZHILIAN("智联招聘"),
    BOSS("Boss直聘"),
    LIEPIN("猎聘"),
    JOB51("前程无忧"),
    LAGOU("拉勾网"),
    SHIXISENG("实习僧"),
    OFFERTODAY("OfferToday"),
    JOBSDB("JobsDB"),
    CTGOODJOBS("CTgoodjobs"),
    EFINANCIALCAREERS("eFinancialCareers"),
    NOWCODER("牛客网"),
    YINGJIESHENG("应届生"),
    UNKNOWN("未知平台");

    // 获取枚举值的描述
    private final String platformName;

    // 构造函数
    Platform(String platformName) {
        this.platformName = platformName;
    }

}

