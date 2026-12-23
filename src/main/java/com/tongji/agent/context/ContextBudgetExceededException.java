package com.tongji.agent.context;

public final class ContextBudgetExceededException extends RuntimeException {
    private final ContextEnvelope.BudgetSummary budgetSummary;

    public ContextBudgetExceededException(ContextEnvelope.BudgetSummary budgetSummary) {
        super("上下文超出限制");
        this.budgetSummary = budgetSummary;
    }

    public ContextEnvelope.BudgetSummary budgetSummary() {
        return budgetSummary;
    }
}
