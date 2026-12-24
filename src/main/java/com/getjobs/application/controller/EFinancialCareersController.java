package com.getjobs.application.controller;

import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** eFinancialCareers 控制器（复用 Board 引擎） */
@RestController
@RequestMapping("/api/efinancialcareers")
public class EFinancialCareersController extends AbstractBoardController {
    @Override
    protected String platform() { return "efinancialcareers"; }
    @Override
    protected String label() { return "eFinancialCareers"; }
    @Override
    protected String loginUrl() { return "https://www.efinancialcareers.hk/login"; }
}
