/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.artifacts;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.tools.*;

import java.util.*;
import java.util.concurrent.*;

/**
 * The left side of the example: the same orders and the same question as the handoff, passed
 * on by copy. Code lists the customer's orders with the same tool, turns them into text, and
 * one model call writes the selected orders back.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
@ToolName("pass_by_copy")
@LLMDescription("List a customer's orders and have a model write the selected ones out")
@Impact(ToolImpact.READ_ONLY)
public class PassByCopyDoer extends AbstractDoer<CustomerQuestion, PassedByCopy> {
    public PassByCopyDoer(Identifiable parent) {
        super(parent);
    }

    @Override
    public PassedByCopy execute(JobContext<PassedByCopy> context) throws LLMReadableCheckedException {
        try {
            CustomerOrdersTool list = new CustomerOrdersTool(this);
            CustomerId customer = new CustomerId();
            customer.setCustomerId(getInput().getCustomerId());
            list.setInput(customer);
            List<OrderCopy> asText = new ArrayList<>();
            for (OrderRecord record : submitInStep(list).get().getOrders()) {
                asText.add(new OrderCopy(record));
            }
            // region copy
            OrdersToPass orders = new OrdersToPass();
            orders.setQuestion(getInput().getQuestion());
            orders.setOrders(asText);
            PassOnByCopyTool call = new PassOnByCopyTool(this);
            call.setInput(orders);
            return submitInStep(call).get();
            // endregion
        }
        catch (ExecutionException | InterruptedException e) {
            throw LLMReadableCheckedException.unwrap(e);
        }
    }
}
