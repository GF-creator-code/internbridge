package com.getjobs.application.controller;

import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** CTgoodjobs 控制器（复用 Board 引擎） */
@RestController
@RequestMapping("/api/ctgoodjobs")
public class CtgoodjobsController extends AbstractBoardController {
    @Override
    protected String platform() { return "ctgoodjobs"; }
    @Override
    protected String label() { return "CTgoodjobs"; }
    @Override
    protected String loginUrl() { return "https://www.ctgoodjobs.hk/member/login/"; }
}
