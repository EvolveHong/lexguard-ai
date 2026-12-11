-- ============================================================================
-- LexGuard AI（智慧笔录法制辅助平台）· MySQL 8.0 初始化脚本（结构 + 完整实战测试数据）
-- 说明：执行前确保本机 MySQL 3306 运行正常；脚本幂等可重复执行。
-- ============================================================================

CREATE DATABASE IF NOT EXISTS `lexguard_ai`
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_0900_ai_ci;

USE `lexguard_ai`;

-- ----------------------------------------------------------------------------
-- 1. 案件基础信息表（含 ABAC 权限属性 org_id / org_path / handler_ids）
-- ----------------------------------------------------------------------------
DROP TABLE IF EXISTS `lg_case_info`;
CREATE TABLE `lg_case_info` (
  `case_id`      VARCHAR(64)  NOT NULL COMMENT '案件唯一ID',
  `case_no`      VARCHAR(64)  NOT NULL COMMENT '案件编号',
  `case_name`    VARCHAR(255) NOT NULL COMMENT '案件名称',
  `case_type`    VARCHAR(32)  NOT NULL COMMENT '案件类型：行政案件 / 刑事案件',
  `case_reason`  VARCHAR(64)  NOT NULL COMMENT '案由/罪名：赌博 / 盗窃 等',
  `org_id`       VARCHAR(64)  NOT NULL COMMENT '办案单位ID（ABAC过滤核心）',
  `org_name`     VARCHAR(128) NOT NULL COMMENT '办案单位名称',
  `org_path`     VARCHAR(128) NOT NULL COMMENT '行政区划层级路径（如 3301/330102，供市局法制审核员前缀放行）',
  `handler_ids`  JSON         NOT NULL COMMENT '主办与协办民警ID数组（ABAC过滤核心）',
  `is_minor`     TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '是否涉未成年人（0否 1是，用于CONTEXTUAL语境规则条件）',
  `create_time`  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time`  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`case_id`),
  KEY `idx_org_id` (`org_id`),
  KEY `idx_org_path` (`org_path`)
) ENGINE=InnoDB COMMENT='案件基础信息表';

-- ----------------------------------------------------------------------------
-- 2. 涉案人员基础表（含实名证件号 & 办案区入出区状态，供 MCP 工具查询）
-- ----------------------------------------------------------------------------
DROP TABLE IF EXISTS `lg_person_info`;
CREATE TABLE `lg_person_info` (
  `person_id`       VARCHAR(64)  NOT NULL COMMENT '人员唯一ID',
  `case_id`         VARCHAR(64)  NOT NULL COMMENT '所属案件ID',
  `person_name`     VARCHAR(64)  NOT NULL COMMENT '姓名',
  `id_no`           VARCHAR(32)  NOT NULL COMMENT '实名核录身份证号（入图谱前必须脱敏+Hash）',
  `person_role`     VARCHAR(32)  NOT NULL COMMENT '角色：嫌疑人 / 证人 / 被害人',
  `in_zone_status`  TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '入出区状态：0未入区 1在办案区 2已出区',
  `entry_time`      DATETIME     NULL COMMENT '入区时间',
  `exit_time`       DATETIME     NULL COMMENT '出区时间',
  `create_time`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`person_id`),
  KEY `idx_case_id` (`case_id`),
  KEY `idx_id_no` (`id_no`)
) ENGINE=InnoDB COMMENT='涉案人员与入出区基础表';

-- ----------------------------------------------------------------------------
-- 3. 审讯与笔录主表（权威原文存储为原始富文本 <p> 数组 JSON）
-- ----------------------------------------------------------------------------
DROP TABLE IF EXISTS `lg_inquest_info`;
CREATE TABLE `lg_inquest_info` (
  `inquest_id`   VARCHAR(64) NOT NULL COMMENT '审讯ID',
  `document_id`  VARCHAR(64) NOT NULL COMMENT '笔录文书ID',
  `case_id`      VARCHAR(64) NOT NULL COMMENT '案件ID',
  `person_id`    VARCHAR(64) NOT NULL COMMENT '被讯问/询问人ID',
  `record_type`  VARCHAR(32) NOT NULL COMMENT '笔录类型：讯问笔录 / 询问笔录',
  `inquest_num`  INT         NOT NULL DEFAULT 1 COMMENT '第几次讯问/询问',
  `start_time`   DATETIME    NOT NULL COMMENT '笔录开始时间（供笔录分身时间窗冲突检测）',
  `end_time`     DATETIME    NULL COMMENT '笔录结束时间',
  `raw_html_json` MEDIUMTEXT NOT NULL COMMENT '富文本段落数组 JSON（兼容现有智能笔录V2编辑器格式）',
  `update_time`  DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`inquest_id`),
  UNIQUE KEY `uk_document_id` (`document_id`),
  KEY `idx_case_person` (`case_id`, `person_id`)
) ENGINE=InnoDB COMMENT='审讯笔录权威表';

-- ----------------------------------------------------------------------------
-- 4. 红线与语境词表（支撑 L0 AC 自动机 STRICT 直出 + CONTEXTUAL 按需触发）
-- ----------------------------------------------------------------------------
DROP TABLE IF EXISTS `lg_typo_dict`;
CREATE TABLE `lg_typo_dict` (
  `id`              BIGINT       NOT NULL AUTO_INCREMENT,
  `trigger_word`    VARCHAR(64)  NOT NULL COMMENT '命中词/触发词',
  `suggest_word`    VARCHAR(64)  NOT NULL COMMENT '建议规范词',
  `match_mode`      VARCHAR(16)  NOT NULL DEFAULT 'STRICT' COMMENT 'STRICT=无条件硬错词直出；CONTEXTUAL=需交9B结合语境复核',
  `condition_expr`  VARCHAR(128) NULL COMMENT '语境生效条件（如 recordType=讯问笔录 / isMinor=true，空=通用）',
  `rule_desc`       VARCHAR(512) NOT NULL COMMENT '错误原因或语境判别规则说明（CONTEXTUAL命中的会拼入9B user末尾）',
  `enabled_flg`     TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '1启用 0停用',
  `update_time`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_trigger_mode` (`trigger_word`, `match_mode`)
) ENGINE=InnoDB COMMENT='混淆红线词表与语境规范规则表';

-- ----------------------------------------------------------------------------
-- 5. 两级六要素配置字典表（一级固定 R01~R06，二级按笔录类型与案由灵活配置）
-- ----------------------------------------------------------------------------
DROP TABLE IF EXISTS `lg_element_dict`;
CREATE TABLE `lg_element_dict` (
  `element_code`  VARCHAR(32)  NOT NULL COMMENT '二级要素编码',
  `parent_code`   VARCHAR(16)  NOT NULL COMMENT '一级固定编码：R01何人 R02何时 R03何地 R04何事 R05何因 R06何果',
  `parent_name`   VARCHAR(32)  NOT NULL COMMENT '一级要素名称',
  `element_name`  VARCHAR(128) NOT NULL COMMENT '二级具体检查项名称',
  `record_type`   VARCHAR(32)  NULL COMMENT '适用笔录类型（空=全适用）',
  `case_reason`   VARCHAR(64)  NULL COMMENT '适用案由（空=全适用）',
  `is_required`   TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '是否打印前必填项（1是 0否）',
  `sort_no`       INT          NOT NULL DEFAULT 0,
  PRIMARY KEY (`element_code`),
  KEY `idx_filter` (`record_type`, `case_reason`)
) ENGINE=InnoDB COMMENT='两级六要素配置字典表';

-- ----------------------------------------------------------------------------
-- 6. 法律文档版本主表（支撑 DRAFT -> PENDING -> ACTIVE -> DEPRECATED 零空窗发布）
-- ----------------------------------------------------------------------------
DROP TABLE IF EXISTS `lg_law_doc`;
CREATE TABLE `lg_law_doc` (
  `id`                BIGINT        NOT NULL AUTO_INCREMENT,
  `law_code`          VARCHAR(64)   NOT NULL COMMENT '同一部法律的永久唯一编码（如 LAW_ZAGL_CF）',
  `law_name`          VARCHAR(255)  NOT NULL COMMENT '法律全称',
  `version`           VARCHAR(64)   NOT NULL COMMENT '版本号（如 2012_v1 / 2026_v2）',
  `doc_type`          VARCHAR(32)   NOT NULL DEFAULT 'STATUTE' COMMENT 'STATUTE成文法 / INTERPRETATION司法解释 / NOTICE红头通知',
  `status`            VARCHAR(16)   NOT NULL DEFAULT 'DRAFT' COMMENT 'DRAFT / PENDING / ACTIVE / DEPRECATED',
  `effective_date`    DATE          NOT NULL COMMENT '生效日期',
  `expire_date`       DATE          NOT NULL DEFAULT '9999-12-31' COMMENT '失效日期',
  `article_count`     INT           NOT NULL DEFAULT 0 COMMENT '切分出的父条文总数',
  `audit_missing_nos` VARCHAR(512)  NULL COMMENT '条号连续性审计缺失列表（空表示无跳号）',
  `char_loss_rate`    DECIMAL(5,2)  NOT NULL DEFAULT 0.00 COMMENT '字符守恒误差率(%)',
  `create_time`       DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `publish_time`      DATETIME      NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_code_ver` (`law_code`, `version`),
  KEY `idx_status_date` (`status`, `effective_date`, `expire_date`)
) ENGINE=InnoDB COMMENT='法律文档版本与审计主表';

-- ----------------------------------------------------------------------------
-- 7. 法律父块权威存储表（与 ES lg_law_parent 保持一致，支撑 articleHash 增量 Diff）
-- ----------------------------------------------------------------------------
DROP TABLE IF EXISTS `lg_law_parent`;
CREATE TABLE `lg_law_parent` (
  `parent_id`      VARCHAR(128) NOT NULL COMMENT '父块主键：lawCode_version_ARTxx',
  `law_code`       VARCHAR(64)  NOT NULL,
  `law_name`       VARCHAR(255) NOT NULL,
  `version`        VARCHAR(64)  NOT NULL,
  `part_title`     VARCHAR(255) NULL DEFAULT '',
  `chapter_title`  VARCHAR(255) NULL DEFAULT '',
  `article_no`     VARCHAR(64)  NOT NULL COMMENT '如 第七十条 / 第一百三十三条之一',
  `article_seq`    DOUBLE       NOT NULL COMMENT '单调递增序数，如 70.0 / 133.1',
  `article_hash`   VARCHAR(32)  NOT NULL COMMENT 'md5(full_text)，用于修正案增量 Diff',
  `status`         VARCHAR(16)  NOT NULL DEFAULT 'DRAFT',
  `effective_date` DATE         NOT NULL,
  `expire_date`    DATE         NOT NULL DEFAULT '9999-12-31',
  `full_text`      MEDIUMTEXT   NOT NULL COMMENT '完整法条原文',
  `create_time`    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`parent_id`),
  KEY `idx_code_status_art` (`law_code`, `status`, `article_no`)
) ENGINE=InnoDB COMMENT='法律父块权威表';

-- ----------------------------------------------------------------------------
-- 8. 打印签字前强拦截与强制放行审计日志表
-- ----------------------------------------------------------------------------
DROP TABLE IF EXISTS `lg_print_audit`;
CREATE TABLE `lg_print_audit` (
  `id`           BIGINT       NOT NULL AUTO_INCREMENT,
  `document_id`  VARCHAR(64)  NOT NULL,
  `case_id`      VARCHAR(64)  NOT NULL,
  `operator_id`  VARCHAR(64)  NOT NULL COMMENT '操作民警ID',
  `block_reason` VARCHAR(512) NOT NULL COMMENT '拦截原因（未处理红线错字/缺失必填要素）',
  `force_flag`   TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '0正常拦截 1民警确认强制打印',
  `force_remark` VARCHAR(255) NULL COMMENT '强制打印说明',
  `create_time`  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_doc_id` (`document_id`)
) ENGINE=InnoDB COMMENT='打印签字强拦截审计日志表';

-- ----------------------------------------------------------------------------
-- 9. 离线 Eval 评测 Golden Set 样本表
-- ----------------------------------------------------------------------------
DROP TABLE IF EXISTS `lg_eval_sample`;
CREATE TABLE `lg_eval_sample` (
  `sample_id`                VARCHAR(64)  NOT NULL,
  `title`                    VARCHAR(128) NOT NULL,
  `case_type`                VARCHAR(32)  NOT NULL,
  `case_reason`              VARCHAR(64)  NOT NULL,
  `record_type`              VARCHAR(32)  NOT NULL,
  `note_segments_json`       MEDIUMTEXT   NOT NULL,
  `expected_conflicts_json`  JSON         NOT NULL COMMENT '法制专家标注的预期矛盾结论数组',
  `expected_typos_json`      JSON         NOT NULL COMMENT '法制专家标注的预期错别字数组',
  `source_type`              VARCHAR(16)  NOT NULL DEFAULT 'EXPERT' COMMENT 'EXPERT专家标注 / ONLINE_FEEDBACK线上误报回流',
  `enabled_flg`              TINYINT(1)   NOT NULL DEFAULT 1,
  `create_time`              DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`sample_id`)
) ENGINE=InnoDB COMMENT='离线 Eval 黄金评测集样本表';

-- ============================================================================
-- 预置完整实战测试数据
-- ============================================================================

-- 1) 案件数据：C001（城东派出所 · 张某赌博案）与 C002（城西派出所 · 跨所 ABAC 隔离 + 同名无证“张伟”隔离测试案）
INSERT INTO `lg_case_info` VALUES
('C001', 'A330102202607150001', '张某城东棋牌室组织赌博案', '行政案件', '赌博', 'ORG_CHENGDONG', '城东派出所', '3301/330102', '["P10086","P10087"]', 0, NOW(), NOW()),
('C002', 'A330103202607180002', '王某城西小区盗窃电动车案', '刑事案件', '盗窃', 'ORG_CHENGXI',   '城西派出所', '3301/330103', '["P20001"]',          0, NOW(), NOW());

-- 2) 实名涉案人员（均有身份证号，供 L1 实名跨案唯一图谱与 MCP 入出区查询）
INSERT INTO `lg_person_info` VALUES
('PER_001', 'C001', '张某', '330102199001011234', '嫌疑人', 1, '2026-07-16 09:30:00', NULL, NOW()),
('PER_002', 'C001', '李某', '330102199205056789', '证人',   1, '2026-07-16 09:45:00', NULL, NOW()),
('PER_003', 'C002', '王某', '330103198811114321', '嫌疑人', 1, '2026-07-18 14:00:00', NULL, NOW());

-- 3) 审讯笔录数据（D001 含硬错字“赌咨”“诚东派出所”、语境错词“询问”、3万 vs 5万金额矛盾、同伙“李明/李铭”和无证“张伟”）
INSERT INTO `lg_inquest_info` VALUES
('INQ_9001', 'D001', 'C001', 'PER_001', '讯问笔录', 1, '2026-07-16 10:00:00', NULL,
 '["<p p_id=\\"QA_01\\" class=\\"question\\" data-time=\\"2026-07-16 10:01:00\\">问：我是诚东派出所民警，现因你涉嫌赌博对你进行询问，2026年7月15日晚你在哪里？</p>","<p p_id=\\"QA_02\\" class=\\"answer\\" data-time=\\"2026-07-16 10:01:30\\">答：2026年7月15日晚上8点，我在城东棋牌室组织了李明、张伟等5个人<b>打牌</b>，搞了点抽水，收了&nbsp;赌咨3万余元。</p>","<p p_id=\\"QA_03\\" class=\\"question\\" data-time=\\"2026-07-16 10:03:00\\">问：赌资具体放在哪里，怎么分成的？依据治安管理处罚法第七十条规定你要如实交代。</p>","<p p_id=\\"QA_04\\" class=\\"answer\\" data-time=\\"2026-07-16 10:05:00\\">答：赢了钱还没来得及分，反正一共就5万块赌资，全都由李铭帮我记账，凌晨2点就被你们抓了。</p>"]',
 NOW()),
('INQ_9002', 'D002', 'C001', 'PER_002', '询问笔录', 1, '2026-07-16 10:10:00', '2026-07-16 10:40:00',
 '["<p p_id=\\"QA_01\\" class=\\"question\\" data-time=\\"2026-07-16 10:12:00\\">问：2026年7月15日晚你在城东棋牌室看到了什么？</p>","<p p_id=\\"QA_02\\" class=\\"answer\\" data-time=\\"2026-07-16 10:14:00\\">答：张某组织我们在城东棋牌室打牌，现场抽头渔利一共收了5万元赌资，同伙张伟负责望风收钱。</p>"]',
 NOW()),
('INQ_9003', 'D003', 'C002', 'PER_003', '讯问笔录', 1, '2026-07-18 14:20:00', '2026-07-18 15:00:00',
 '["<p p_id=\\"QA_01\\" class=\\"question\\" data-time=\\"2026-07-18 14:20:00\\">问：2026年7月17日晚你是如何盗窃电动车的？</p>","<p p_id=\\"QA_02\\" class=\\"answer\\" data-time=\\"2026-07-18 14:22:00\\">答：我和城西认识的朋友张伟用铁锤把车棚门敲开，偷走了一辆价值4500元的电动车。</p>"]',
 NOW());

-- 4) 红线硬错词（STRICT）+ 语境规范词（CONTEXTUAL）
INSERT INTO `lg_typo_dict` (`trigger_word`, `suggest_word`, `match_mode`, `condition_expr`, `rule_desc`, `enabled_flg`) VALUES
('赌咨',       '赌资',       'STRICT',     NULL,                   '语音转写同音硬错词：应为“赌资”', 1),
('做案',       '作案',       'STRICT',     NULL,                   '高频形近硬错词：应为“作案”', 1),
('居留',       '拘留',       'STRICT',     NULL,                   '公安法律术语同音错词：强制措施应为“拘留”', 1),
('协警',       '辅警',       'STRICT',     NULL,                   '公安部规范用语红线词：统一规范表述为“辅警”', 1),
('诚东派出所', '城东派出所', 'STRICT',     NULL,                   '本地单位专有地名语音转写错词：应为“城东派出所”', 1),
('询问',       '讯问',       'CONTEXTUAL', 'recordType=讯问笔录',  '对犯罪嫌疑人应当使用“讯问”，对证人/被害人才使用“询问”；请结合当前发问对象判断是否违规', 1),
('敲开',       '撬开',       'CONTEXTUAL', NULL,                   '若语境为使用工具暴力破坏门锁，应为“撬开”；若为正常敲门使他人开门则合法', 1),
('抓获',       '依法传唤',   'CONTEXTUAL', 'isMinor=true',         '涉未成年人笔录规范：不得使用“抓获/审讯”等表述，应规范为“依法传唤/依法询问”', 1);

-- 5) 两级六要素字典
INSERT INTO `lg_element_dict` VALUES
('E_01', 'R01', '何人', '涉案人员身份、角色与同伙关系', NULL,       NULL,   1, 1),
('E_02', 'R02', '何时', '违法犯罪发生起止时间',         NULL,       NULL,   1, 2),
('E_03', 'R03', '何地', '违法犯罪具体实施地点',         NULL,       NULL,   1, 3),
('E_04', 'R04', '何事', '违法犯罪具体行为经过与手段',   NULL,       NULL,   1, 4),
('E_05', 'R04', '何事', '涉案赌资金额与参赌人数',       '讯问笔录', '赌博', 1, 5),
('E_06', 'R06', '何果', '分赃去向及抽头渔利比例',       '讯问笔录', '赌博', 0, 6),
('E_07', 'R05', '何因', '违法犯罪动机与预谋起因',       NULL,       NULL,   0, 7),
('E_08', 'R04', '何事', '作案工具来源与销赃去向',       '讯问笔录', '盗窃', 1, 8),
('E_09', 'R02', '何时', '目击感知时间与观察位置',       '询问笔录', NULL,   1, 9);

-- 6) 离线 Eval 黄金评测集（预置 3 条核心代表样例）
INSERT INTO `lg_eval_sample` VALUES
('EVAL_001', '张某赌资金额前后矛盾样例', '行政案件', '赌博', '讯问笔录',
 '["<p p_id=\\"Q1\\" class=\\"answer\\">答：我在城东棋牌室收了赌咨3万余元。</p>","<p p_id=\\"Q2\\" class=\\"answer\\">答：其实一共就5万块赌资还没分。</p>"]',
 '["赌资金额前后供述矛盾（3万余元与5万块不一致）"]', '["赌咨->赌资"]', 'EXPERT', 1, NOW()),
('EVAL_002', '时间地点一致无矛盾阴性样例', '行政案件', '赌博', '讯问笔录',
 '["<p p_id=\\"Q1\\" class=\\"answer\\">答：昨晚8点我在城东棋牌室打牌输了500元。</p>","<p p_id=\\"Q2\\" class=\\"answer\\">答：确实是晚上8点去的，一共只带了500元。</p>"]',
 '[]', '[]', 'EXPERT', 1, NOW()),
('EVAL_003', '盗窃工具语境错字样例', '刑事案件', '盗窃', '讯问笔录',
 '["<p p_id=\\"Q1\\" class=\\"answer\\">答：我用铁锤把车棚门敲开，做案偷走一辆电动车。</p>"]',
 '[]', '["做案->作案","敲开->撬开"]', 'EXPERT', 1, NOW());
