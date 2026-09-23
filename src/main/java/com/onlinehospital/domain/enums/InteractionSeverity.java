package com.onlinehospital.domain.enums;

/** 药物相互作用严重度。有向图里存的是边上的属性，不是节点的。 */
public enum InteractionSeverity {
    MINOR,
    MODERATE,
    MAJOR,
    CONTRAINDICATED;

    /** 是否必须人工干预 */
    public boolean requiresAction() {
        return this == MAJOR || this == CONTRAINDICATED;
    }

    public ReviewVerdict toVerdict() {
        return switch (this) {
            case MINOR -> ReviewVerdict.PASS;
            case MODERATE -> ReviewVerdict.WARN;
            case MAJOR, CONTRAINDICATED -> ReviewVerdict.BLOCK;
        };
    }
}
