package com.getjobs.application.controller;

import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 牛客网 控制器（复用 Board 引擎） */
@RestController
@RequestMapping("/api/nowcoder")
public class NowcoderController extends AbstractBoardController {
    @Override
    protected String platform() { return "nowcoder"; }
    @Override
    protected String label() { return "牛客网"; }
    @Override
    protected String loginUrl() { return "https://www.nowcoder.com/login"; }
}
