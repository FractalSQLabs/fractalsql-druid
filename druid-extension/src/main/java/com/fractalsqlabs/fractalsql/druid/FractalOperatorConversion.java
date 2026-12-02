/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.druid;

import com.google.inject.Inject;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexInputRef;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlFunction;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlOperator;
import org.apache.calcite.sql.type.SqlTypeFamily;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.druid.math.expr.Expr;
import org.apache.druid.segment.column.ColumnType;
import org.apache.druid.segment.column.RowSignature;
import org.apache.druid.server.security.AuthorizationUtils;
import org.apache.druid.server.security.AuthorizerMapper;
import org.apache.druid.server.security.ResourceAction;
import org.apache.druid.sql.calcite.expression.AuthorizableOperator;
import org.apache.druid.sql.calcite.expression.DruidExpression;
import org.apache.druid.sql.calcite.expression.Expressions;
import org.apache.druid.sql.calcite.expression.OperatorConversions;
import org.apache.druid.sql.calcite.expression.SqlOperatorConversion;
import org.apache.druid.sql.calcite.planner.PlannerContext;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * The SQL binding for one {@code fractal_*} function.
 *
 * <p>Druid's SQL layer turns a SQL call into a native expression; this
 * class does that for one function, mapping each argument onto the
 * native call and leaving the rest to {@link FractalExprMacro}.
 *
 * <p>Each function gets a one-line subclass naming its registry entry;
 * the argument handling is shared here.
 */
public abstract class FractalOperatorConversion implements SqlOperatorConversion {

    @Inject
    private FractalSqlConfig config;

    @Inject
    private AuthorizerMapper authorizers;

    /* One time for all the calls of a statement, so that a call converted twice reads the same both times. */
    private static final Map<PlannerContext, Long> SIGNED_AT = Collections.synchronizedMap(new WeakHashMap<>());

    /** The registry entry for this function. */
    protected abstract FractalFn.Spec spec();

    @Override
    public SqlOperator calciteOperator()
    {
        final FractalFn.Spec s = spec();
        final OperatorConversions.OperatorBuilder<SqlFunction> builder =
                OperatorConversions.operatorBuilder(s.sqlName());

        final SqlTypeFamily[] families = new SqlTypeFamily[s.arity()];
        for (int i = 0; i < s.arity(); i++) {
            switch (s.argTypes()[i]) {
                case ARRAY:
                    // A vector may be a Druid ARRAY column or the core's
                    // text form -- CSV or bracketed JSON. The operand
                    // type is therefore left open: the function reads
                    // whichever it is given, and a text literal needs no
                    // nesting to be passed.
                    families[i] = SqlTypeFamily.ANY;
                    break;
                case STRING:
                    families[i] = SqlTypeFamily.CHARACTER;
                    break;
                default:
                    families[i] = SqlTypeFamily.NUMERIC;
            }
        }
        // Druid's builder needs the operand list set even when it is
        // empty -- a zero-argument function still has one.
        builder.operandTypes(families);
        builder.requiredOperands(s.arity());

        switch (s.retType()) {
            case DOUBLE:
                builder.returnTypeNonNull(SqlTypeName.DOUBLE);
                break;
            case BIGINT:
                builder.returnTypeNullable(SqlTypeName.BIGINT);
                break;
            default:
                builder.returnTypeNullable(SqlTypeName.VARCHAR);
        }
        builder.functionCategory(SqlFunctionCategory.USER_DEFINED_FUNCTION);
        final SqlFunction function = builder.build();
        final FractalSqlAccess.Need need = FractalSqlAccess.needOf(s.sqlName());
        return need == null ? function : new GuardedFunction(function, need);
    }

    /** A function whose use in a SQL statement needs a permission, which Druid checks with the statement's others. */
    static final class GuardedFunction extends SqlFunction implements AuthorizableOperator {
        private final FractalSqlAccess.Need need;

        GuardedFunction(SqlFunction function, FractalSqlAccess.Need need)
        {
            super(function.getName(), function.getKind(), function.getReturnTypeInference(),
                    function.getOperandTypeInference(), function.getOperandTypeChecker(), function.getFunctionType());
            this.need = need;
        }

        /** A planner evaluates a deterministic call on constants itself; these have effects, or cost money. */
        @Override
        public boolean isDeterministic()
        {
            return false;
        }

        @Override
        public Set<ResourceAction> computeResources(SqlCall call, boolean inputSourceTypeSecurityEnabled)
        {
            return Set.of(need.permission());
        }
    }

    @Override
    public DruidExpression toDruidExpression(
            PlannerContext plannerContext,
            RowSignature signature,
            RexNode rexNode)
    {
        final List<RexNode> operands =
                rexNode instanceof RexCall ? ((RexCall) rexNode).getOperands() : List.of();
        final List<DruidExpression> converted = new ArrayList<>(operands.size());
        for (RexNode operand : operands) {
            converted.add(convert(plannerContext, signature, operand));
        }
        return call(plannerContext, spec(), operands, converted);
    }

    /**
     * The native call of a function, signed when the function is guarded and this statement's user may use it.
     *
     * <p>Druid has already refused the statement if the user lacks the permission ({@link GuardedFunction} declares
     * it). The permission is asked again here so that no way of reaching this method can sign for someone without it.
     */
    private DruidExpression call(PlannerContext plannerContext, FractalFn.Spec s, List<RexNode> operands,
            List<DruidExpression> args)
    {
        final DruidExpression unsigned = DruidExpression.fromFunctionCall(s.nativeName(), args);
        final FractalSqlAccess.Need need = FractalSqlAccess.needOf(s.sqlName());
        if (need == null || config == null || authorizers == null || config.openInQueries(need)
                || !FractalSqlAccess.signable(s.sqlName())) {
            return unsigned;
        }
        // An explanation runs nothing, so its plan needs no signature to be copied from. A task's plan is stored where
        // readers of its datasource can see it, so the operator says whether tasks are signed.
        final boolean task = "msq-task".equals(plannerContext.getEngine().name());
        if (plannerContext.getExplainAttributes() != null || task && !config.operatorBool("sql.sign_tasks")) {
            return unsigned;
        }
        final byte[] key = config.signingKey();
        if (key == null || !AuthorizationUtils.authorizeAllResourceActions(plannerContext.getAuthenticationResult(),
                List.of(need.permission()), authorizers).allowBasicAccess()) {
            return unsigned;
        }
        // Only what is a constant in the statement is covered. Parsing anything else could run it: Druid evaluates a
        // call whose arguments are all constants as it parses it.
        final List<Expr> constants = new ArrayList<>(args.size());
        for (int i = 0; i < args.size(); i++) {
            final Expr parsed = isConstant(operands.get(i))
                    ? plannerContext.parseExpression(args.get(i).getExpression()) : null;
            constants.add(parsed != null && parsed.isLiteral() ? parsed : null);
        }
        // An argument that is not covered can be given any value by whoever copies the call, which a call that changes
        // state must not allow.
        if (need == FractalSqlAccess.Need.MANAGE && constants.contains(null)) {
            return unsigned;
        }
        final long expires = FractalSqlStamp.expiry(
                SIGNED_AT.computeIfAbsent(plannerContext, p -> System.currentTimeMillis() / 1000), task,
                need == FractalSqlAccess.Need.MANAGE,
                plannerContext.queryContext().getTimeout(config.defaultQueryTimeoutMillis()),
                config.operatorLong("sql.signature_ttl_seconds"));
        final List<DruidExpression> signed = new ArrayList<>(args);
        signed.add(DruidExpression.ofStringLiteral(FractalSqlStamp.sign(key, s.nativeName(), expires, constants)));
        return DruidExpression.fromFunctionCall(s.nativeName(), signed);
    }

    /** A literal, or an array written out of literals. */
    static boolean isConstant(RexNode node)
    {
        if (node instanceof RexLiteral) {
            return true;
        }
        if (!(node instanceof RexCall)) {
            return false;
        }
        final String name = ((RexCall) node).getOperator().getName();
        return ("ARRAY".equals(name) || "ARRAY_CONSTRUCTOR".equals(name))
                && ((RexCall) node).getOperands().stream().allMatch(FractalOperatorConversion::isConstant);
    }

    /**
     * Convert one argument to a native expression.
     *
     * <p>Columns become column references, literals become literals, an
     * {@code ARRAY[...]} constructor becomes Druid's own array
     * constructor, and a call to another function becomes a call
     * to that function's native expression.
     */
    private DruidExpression convert(
            PlannerContext plannerContext,
            RowSignature signature,
            RexNode operand)
    {
        if (operand instanceof RexInputRef) {
            final int index = ((RexInputRef) operand).getIndex();
            if (index < 0 || index >= signature.size()) {
                throw new IllegalArgumentException(
                        "fractalsql: could not resolve the column argument: " + operand);
            }
            return DruidExpression.fromColumn(signature.getColumnName(index));
        }

        if (operand instanceof RexLiteral) {
            final RexLiteral literal = (RexLiteral) operand;
            final SqlTypeName typeName = literal.getTypeName();

            // A character literal. Calcite's NlsString.toString() carries a
            // charset prefix ("_UTF-16LE'...'"), so the value has to be
            // asked for as a plain String.
            if (SqlTypeName.CHAR == typeName || SqlTypeName.VARCHAR == typeName) {
                final String text = literal.getValueAs(String.class);
                return DruidExpression.ofLiteral(
                        ColumnType.STRING,
                        DruidExpression.stringLiteral(text == null ? "" : text));
            }

            final Object value = literal.getValue();
            if (value instanceof Number) {
                return DruidExpression.ofLiteral(
                        ColumnType.DOUBLE,
                        DruidExpression.doubleLiteral(((Number) value).doubleValue()));
            }
            if (value instanceof Object[] || value instanceof List) {
                // An array literal: build it with Druid's array constructor.
                final List<DruidExpression> elements = new ArrayList<>();
                if (value instanceof Object[]) {
                    for (Object element : (Object[]) value) {
                        elements.add(literalElement(element));
                    }
                } else {
                    for (Object element : (List<?>) value) {
                        elements.add(literalElement(element));
                    }
                }
                return DruidExpression.fromFunctionCall("array", elements);
            }
            if (value != null) {
                return DruidExpression.ofLiteral(
                        ColumnType.STRING,
                        DruidExpression.stringLiteral(value.toString()));
            }
            return DruidExpression.fromExpression("null");
        }

        if (operand instanceof RexCall) {
            final RexCall call = (RexCall) operand;
            final String operatorName = call.getOperator().getName();

            if ("ARRAY_CONSTRUCTOR".equals(operatorName) || "ARRAY".equals(operatorName)) {
                final List<DruidExpression> elements = new ArrayList<>();
                for (RexNode element : call.getOperands()) {
                    elements.add(convert(plannerContext, signature, element));
                }
                return DruidExpression.fromFunctionCall("array", elements);
            }

            // A call to another function: keep it a call.
            final FractalFn.Spec nested = FractalFn.findByName(operatorName);
            if (nested != null) {
                final List<DruidExpression> args = new ArrayList<>();
                for (RexNode arg : call.getOperands()) {
                    args.add(convert(plannerContext, signature, arg));
                }
                return call(plannerContext, nested, call.getOperands(), args);
            }

            // Any other call -- CONCAT, a cast, an arithmetic operator -- is
            // converted the way Druid converts it in any query: a cast carries
            // its type and an operator is not a function of the same name. A
            // demo's argument is often computed, and refusing that would make
            // the functions much less usable than the reference ones.
            final DruidExpression ordinary = Expressions.toDruidExpression(plannerContext, signature, call);
            if (ordinary != null) {
                return ordinary;
            }
            final List<DruidExpression> args = new ArrayList<>();
            for (RexNode arg : call.getOperands()) {
                args.add(convert(plannerContext, signature, arg));
            }
            return DruidExpression.fromFunctionCall(operatorName.toLowerCase(java.util.Locale.ROOT), args);
        }

        throw new IllegalArgumentException(
                "fractalsql: " + spec().sqlName() + "() cannot use this argument: " + operand);
    }

    /** A constant element of an array literal. */
    private static DruidExpression literalElement(Object element)
    {
        if (element instanceof Number) {
            return DruidExpression.ofLiteral(
                    ColumnType.DOUBLE,
                    DruidExpression.doubleLiteral(((Number) element).doubleValue()));
        }
        return DruidExpression.ofLiteral(
                ColumnType.STRING,
                DruidExpression.stringLiteral(String.valueOf(element)));
    }
}
