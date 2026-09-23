-- 药品基础字典 + 相互作用有向图。
--
-- 这**不是测试数据**，是审方功能的前置参考数据：图是空的，相互作用维度就永远查不出东西，
-- 而它查不出东西与「这张处方真的没有相互作用」在库里长得一模一样。
--
-- ⚠️ 但这是一份**最小可用字典**，只为把链路跑通、把图查询的语义固定下来。
-- 上生产必须换成有出处的药品库（国家药品编码 / 说明书数据），
-- 这里每条边只写了「有这条边」，没有写证据等级和文献来源。
--
-- 幂等写法：药品按 code、边按 (from, to) 唯一键去重，且都用 code 查 id ——
-- 不写死自增 id，迁移重跑或换个库都不会错位。
--
-- ⚠️ 下面所有建边的语句都是 INSERT ... SELECT，**匹配不到行时会静默插 0 行而 Flyway 报成功**。
-- 「药品先插、边后建」这个顺序不能动（第一版就把氯吡格雷排在了引用它的边后面）。
-- 边数量的断言在 ConsultationEventSourcingIntegrationTest 之外单独有一条 ——
-- 见 PrescriptionGraphIntegrationTest#theSeededGraphHasExactlyTheExpectedEdges。

-- ---------- 药品（必须全部先于建边语句） ----------

INSERT INTO drug (code, name, generic_name, category, spec, max_daily_dose, dose_unit, contraindications, rx_only)
VALUES ('ASP', '阿司匹林肠溶片', '阿司匹林', '抗血小板', '100mg', 300.000, 'mg',
        JSON_ARRAY(JSON_OBJECT('keyword', '胃溃疡', 'verdict', 'BLOCK', 'note', '可致消化道出血'),
                   JSON_OBJECT('keyword', '哮喘', 'verdict', 'BLOCK', 'note', '阿司匹林哮喘')),
        1),
       ('WARF', '华法林钠片', '华法林', '抗凝血', '2.5mg', 10.000, 'mg',
        JSON_ARRAY(JSON_OBJECT('keyword', '妊娠', 'verdict', 'BLOCK', 'note', '致畸'),
                   JSON_OBJECT('keyword', '胃溃疡', 'verdict', 'WARN', 'note', '出血风险叠加')),
        1),
       ('IBU', '布洛芬缓释胶囊', '布洛芬', '解热镇痛', '200mg', 1200.000, 'mg',
        JSON_ARRAY(JSON_OBJECT('keyword', '胃溃疡', 'verdict', 'WARN', 'note', '胃肠道刺激')),
        1),
       ('CLR', '克拉霉素片', '克拉霉素', '大环内酯类抗菌药', '250mg', 1000.000, 'mg',
        JSON_ARRAY(JSON_OBJECT('keyword', 'QT间期延长', 'verdict', 'BLOCK')),
        1),
       ('SIM', '辛伐他汀片', '辛伐他汀', '调脂药', '20mg', 40.000, 'mg',
        JSON_ARRAY(JSON_OBJECT('keyword', '肝病', 'verdict', 'BLOCK', 'note', '肝毒性叠加')),
        1),
       ('OME', '奥美拉唑肠溶胶囊', '奥美拉唑', '质子泵抑制剂', '20mg', 40.000, 'mg',
        JSON_ARRAY(),
        1),
       ('CLP', '硫酸氢氯吡格雷片', '氯吡格雷', '抗血小板', '75mg', 75.000, 'mg',
        JSON_ARRAY(JSON_OBJECT('keyword', '活动性出血', 'verdict', 'BLOCK')),
        1)
ON DUPLICATE KEY UPDATE name = VALUES(name),
                        generic_name = VALUES(generic_name),
                        category = VALUES(category),
                        spec = VALUES(spec),
                        max_daily_dose = VALUES(max_daily_dose),
                        dose_unit = VALUES(dose_unit),
                        contraindications = VALUES(contraindications);

-- ---------- 有向图的边：from 影响 to ----------
-- 方向不是装饰 —— 临床上要换掉的通常是底物那一侧，反向的严重度也常常不同。

-- 药效学叠加：抗血小板 + 抗凝，出血风险显著升高
INSERT INTO drug_interaction (from_drug_id, to_drug_id, severity, mechanism, description, requires_action)
SELECT f.id, t.id, 'MAJOR', 'PHARMACODYNAMIC_ADDITIVE', '抗血小板与抗凝作用叠加，消化道及颅内出血风险显著升高', 1
FROM drug f, drug t WHERE f.code = 'ASP' AND t.code = 'WARF'
ON DUPLICATE KEY UPDATE severity = VALUES(severity), mechanism = VALUES(mechanism),
                        description = VALUES(description), requires_action = VALUES(requires_action);

-- NSAID 竞争 COX-1 位点，削弱阿司匹林的抗血小板作用
INSERT INTO drug_interaction (from_drug_id, to_drug_id, severity, mechanism, description, requires_action)
SELECT f.id, t.id, 'MODERATE', 'COX1_COMPETITION', '布洛芬竞争性占据 COX-1 位点，削弱阿司匹林抗血小板效应', 0
FROM drug f, drug t WHERE f.code = 'IBU' AND t.code = 'ASP'
ON DUPLICATE KEY UPDATE severity = VALUES(severity), mechanism = VALUES(mechanism),
                        description = VALUES(description), requires_action = VALUES(requires_action);

-- CYP3A4 强抑制 + 底物：说明书黑框警告，横纹肌溶解风险
INSERT INTO drug_interaction (from_drug_id, to_drug_id, severity, mechanism, description, requires_action)
SELECT f.id, t.id, 'CONTRAINDICATED', 'CYP3A4_INHIBITION', '克拉霉素强抑制 CYP3A4，辛伐他汀血药浓度大幅升高，横纹肌溶解风险', 1
FROM drug f, drug t WHERE f.code = 'CLR' AND t.code = 'SIM'
ON DUPLICATE KEY UPDATE severity = VALUES(severity), mechanism = VALUES(mechanism),
                        description = VALUES(description), requires_action = VALUES(requires_action);

-- CYP3A4 竞争：他汀与华法林同经该酶代谢，INR 升高
INSERT INTO drug_interaction (from_drug_id, to_drug_id, severity, mechanism, description, requires_action)
SELECT f.id, t.id, 'MODERATE', 'CYP3A4_COMPETITION', '竞争 CYP3A4 代谢并置换蛋白结合，INR 升高，出血风险增加', 0
FROM drug f, drug t WHERE f.code = 'SIM' AND t.code = 'WARF'
ON DUPLICATE KEY UPDATE severity = VALUES(severity), mechanism = VALUES(mechanism),
                        description = VALUES(description), requires_action = VALUES(requires_action);

-- CYP2C19 抑制：氯吡格雷是前药，需 CYP2C19 活化，PPI 削弱其疗效。
-- 注意方向 —— 是奥美拉唑影响氯吡格雷，反过来不成立。反向查不到东西是正确的，
-- 这条边刚好演示了「为什么相互作用不能用无向图近似」。
INSERT INTO drug_interaction (from_drug_id, to_drug_id, severity, mechanism, description, requires_action)
SELECT f.id, t.id, 'MAJOR', 'CYP2C19_INHIBITION', '奥美拉唑抑制 CYP2C19，氯吡格雷活化受阻，抗血小板疗效下降', 1
FROM drug f, drug t WHERE f.code = 'OME' AND t.code = 'CLP'
ON DUPLICATE KEY UPDATE severity = VALUES(severity), mechanism = VALUES(mechanism),
                        description = VALUES(description), requires_action = VALUES(requires_action);
