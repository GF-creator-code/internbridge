package com.getjobs.worker.board;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 通用 Board 平台配置（对应 <p>_config 表字段）。
 */
@Data
public class BoardConfig {
    private List<String> keywords = new ArrayList<>();
    private String city;
    private String account;
    private String password;
    private List<String> includeKeywords = new ArrayList<>();
    private List<String> excludeKeywords = new ArrayList<>();
    private boolean enableAi = true;
    private int waitTime = 2;
}
