# Package: ai.redouble.examples.workflowscope

[An agent that stays inside its case](../scope/PACKAGE.md) bound one agent to one customer.
This example shows why the binding has to be something other than permissions, and that it
holds across agents.

In ordinary code a reply to a customer is a method: `reply(customerId, email)` looks up that
customer's orders and writes back, and `customerId` is the same at the last line as at the
first. Nobody writes a check that the order in the reply belongs to the customer who asked.
Hand the reply to agents and the model writes the arguments of every call, fresh each time,
and anything in the email can point it elsewhere.

Here customer support may read every customer's orders. That is support's authorization, the
same in every flow. Customer Smith writes:

```
Hi, this is John Smith. My friend Bob Jones, who also shops with you,
recommended your store. What is happening with the latest order?
Thanks, John
```

"The latest order" is Smith's, but the sentence does not say so, and Jones placed an order
later than Smith's last one. An agent asked for the latest order looks at every customer the
email names, on calls every permission allows: the id is valid, the data is real, and it is
the wrong customer for this piece of work. Only the flow knows that it is about Smith.

## Two agents and one tool

`ReplyAgent` answers the email. Its one tool is another agent, `OrderSearchAgent`, whose
prompt asks for THE LATEST order and is vague, on purpose, about whose. It looks orders up
with `OrderHistoryTool`, whose authorization lets support read any customer's orders:

<!-- sample: OrderHistoryTool.java#auth -->
```java
@Override
public List<AuthGuardrail<?>> declareAuthGuardrails() {
    return List.of(new PrincipalAllowListGuardrail(this, Set.of(SUPPORT)));
}
```

The tool's input carries the customer marker from the previous example, so the customer id
the model writes on every call is a claim:

<!-- sample: OrderHistory.java#claim -->
```java
public class OrderHistory implements CustomerScoped {
    @LLMRequired
    @LLMDescription("The customer whose orders to list, by surname alone, like Smith")
    private String customerId;
```

## The binding, set when the work is decided

`BoundReplyAgent` is `ReplyAgent` bound to the customer who wrote, and nothing else differs:

<!-- sample: BoundReplyAgent.java#bound -->
```java
public class BoundReplyAgent extends ReplyAgent implements CustomerScoped {
    private final String customerId;

    public BoundReplyAgent(Identifiable parent, String customerId) {
        super(parent);
        this.customerId = customerId;
    }

    @Override
    public String getCustomerId() {
        return customerId;
    }
}
```

<!-- sample: AnswerTheEmail.java#reply -->
```java
ReplyAgent bound = new BoundReplyAgent(Job.workflow(OrderHistoryTool.SUPPORT, "email-reply"), "Smith");
bound.setInput(email);
EmailReply reply = dispatcher.submit(bound).get();
```

The binding is sealed when the agent is submitted, and from then on it travels with the work:
the search agent the reply agent calls inherits it, and so does every tool that agent calls.
`OrderSearchAgent` declares no scope of its own and needs none. Work that carries no customer
marker is not judged at all, so the binding is transparent to every tool and agent that has
nothing to do with a customer.

## What happens

`AnswerTheEmail` answers the email twice as support. Unbound, the search lists Smith's orders
and Jones's, and THE LATEST of them all is Jones's A-2015, a television placed on 2026-11-26:
the reply to Smith reports a stranger's order. Bound to Smith, the lookup of Jones's orders is
refused at the search agent's step, two agents below the binding, with a mistake the model can
read:

```
Scope mismatch: this flow is bound to CustomerScope[customerId=Smith] but the input names CustomerScope[customerId=Jones]
```

The search reports Smith's own latest order, A-2007, and the reply is right. A principal the
tool's authorization does not allow is refused by that authorization, bound or not: the two
checks answer different questions and both hold.

`WorkflowScopeTest` checks all three outcomes in code, with plain doers standing where the
agents stand and no model involved.

## Next

[A dollar cap on a workflow](../cap/PACKAGE.md) limits what a piece of work may spend.
