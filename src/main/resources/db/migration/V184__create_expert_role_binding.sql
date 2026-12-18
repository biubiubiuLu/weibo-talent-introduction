-- 专家角色字典与专家角色绑定（单选归属模式，初始内置 fyl）
CREATE TABLE expert_role (
    role_code VARCHAR(64) NOT NULL,
    display_name VARCHAR(64) NOT NULL,
    enabled TINYINT(1) NOT NULL DEFAULT 1,
    sort_order INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (role_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO expert_role (role_code, display_name, enabled, sort_order, created_at, updated_at) VALUES
    ('fyl', 'fyl', 1, 10, '2026-12-17 00:00:00.000', '2026-12-17 00:00:00.000');

CREATE TABLE expert_role_binding (
    expert_key VARCHAR(64) NOT NULL,
    role_code VARCHAR(64) NOT NULL,
    updated_by VARCHAR(64) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (expert_key),
    KEY idx_expert_role_binding_role (role_code),
    CONSTRAINT fk_expert_role_binding_role
        FOREIGN KEY (role_code) REFERENCES expert_role(role_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
