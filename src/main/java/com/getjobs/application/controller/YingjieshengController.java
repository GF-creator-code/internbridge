package com.getjobs.application.controller;

import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 应届生 控制器（复用 Board 引擎） */
@RestController
@RequestMapping("/api/yingjiesheng")
public class YingjieshengController extends AbstractBoardController {
    @Override
    protected String platform() { return "yingjiesheng"; }
    @Override
    protected String label() { return "应届生"; }
    @Override
    protected String loginUrl() { return "https://q.yingjiesheng.com/login"; }
}
