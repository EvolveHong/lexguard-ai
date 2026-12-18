package com.lexguard.biz.controller;

import com.lexguard.biz.infrastructure.entity.TypoDictEntity;
import com.lexguard.biz.service.TypoDictService;
import com.lexguard.common.api.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 错别字与语境规范用语词典管理控制器（面向前端词典维护页面直连）。
 *
 * <p>核心职责：提供词条的查询、新增与删除能力；所有写操作均由 {@link TypoDictService} 落库 MySQL 后
 * 同步更新 Redis 版本号并广播事件，确保 ai-server 集群内的 AC 自动机毫秒级热更新。
 */
@RestController
@RequestMapping("/api/dict")
@RequiredArgsConstructor
public class DictController {

    private final TypoDictService typoDictService;

    /**
     * 查询全部错别字/规范用语词典条目（按 ID 升序）。
     *
     * <p>调用方：前端“规范用语词典管理”页面直连。
     */
    @GetMapping("/typo")
    public ApiResponse<List<TypoDictEntity>> listTypos() {
        return ApiResponse.ok(typoDictService.listAll());
    }

    /**
     * 新增一条错别字或语境规范规则，并触发 ai-server AC 自动机集群热重载。
     *
     * <p>调用方：前端“规范用语词典管理”页面直连。
     */
    @PostMapping("/typo")
    public ApiResponse<TypoDictEntity> addTypo(@RequestBody TypoDictEntity entity) {
        return ApiResponse.ok(typoDictService.add(entity));
    }

    /**
     * 按主键删除指定词典规则，并触发 ai-server AC 自动机集群热重载。
     *
     * <p>调用方：前端“规范用语词典管理”页面直连。
     */
    @DeleteMapping("/typo/{id}")
    public ApiResponse<Void> deleteTypo(@PathVariable Long id) {
        typoDictService.delete(id);
        return ApiResponse.ok();
    }
}
