/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.workflowscope;

import ai.redouble.nucleo.guardrails.*;
import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.tools.*;

import java.util.*;

/**
 * Lists one customer's orders. Its authorization is customer support's: the principal
 * {@value #SUPPORT} may read every customer's orders, and any other principal is refused. That
 * answers "may this person read these orders", the same in every flow; which customer a given
 * flow is about is the scope's question, which this tool never asks.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
@ToolName("order_history")
@LLMDescription("List every order one customer placed, by the customer's name")
@Impact(ToolImpact.READ_ONLY)
public class OrderHistoryTool extends AbstractTool<OrderHistory, OrderList> {
    /** The principal allowed to read every customer's orders. */
    public static final String SUPPORT = "support";

    public OrderHistoryTool(Identifiable parent) {
        super(parent);
    }

    @Override
    public JobRequirements getRequirements() {
        JobRequirements requirements = new JobRequirements();
        requirements.setRequiresTransaction(false);
        requirements.setReadOnly(true);
        return requirements;
    }

    // region auth
    @Override
    public List<AuthGuardrail<?>> declareAuthGuardrails() {
        return List.of(new PrincipalAllowListGuardrail(this, Set.of(SUPPORT)));
    }
    // endregion

    @Override
    public OrderList execute(JobResources resources, JobContext<OrderList> context) throws LLMReadableCheckedException {
        List<PlacedOrder> orders = OrderBook.of(getInput().getCustomerId());
        if (orders == null) {
            throw new ResourceNotFoundException("customer", getInput().getCustomerId());
        }
        OrderList list = new OrderList();
        list.setOrders(orders);
        return list;
    }
}
