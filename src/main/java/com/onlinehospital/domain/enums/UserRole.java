package com.onlinehospital.domain.enums;

public enum UserRole {
    PATIENT,
    DOCTOR,
    PHARMACIST,
    ADMIN;

    /**
     * 该角色是否属于「院内工作人员」。
     * 注意：不要用 !isPatient() 去表达「是医生」—— 药师和管理员会一起被卷进来。
     */
    public boolean isStaff() {
        return this != PATIENT;
    }
}
