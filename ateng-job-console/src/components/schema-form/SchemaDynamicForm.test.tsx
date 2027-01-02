/**
 * SchemaDynamicForm 动态表单渲染、校验阻断、数组操作、双向模式切换与降级测试。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import { describe, expect, it, vi } from 'vitest';
import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { SchemaDynamicForm } from './SchemaDynamicForm';

const SAMPLE_SCHEMA = JSON.stringify({
  $schema: 'https://json-schema.org/draft/2020-12/schema',
  type: 'object',
  required: ['orderNo'],
  properties: {
    orderNo: { type: 'string', minLength: 3, description: '业务订单号' },
    retryLimit: { type: 'integer', minimum: 1, maximum: 10, default: 2 },
    notifyEmail: { type: 'string', format: 'email' },
    dryRun: { type: 'boolean', default: false },
    tags: { type: 'array', items: { type: 'string' } },
  },
});

describe('SchemaDynamicForm', () => {
  it('拦截非法表单输入并在修正后成功提交与支持数组增删', async () => {
    const user = userEvent.setup();
    const onSubmit = vi.fn();

    render(
      <SchemaDynamicForm
        schemaJson={SAMPLE_SCHEMA}
        defaultParamsJson={null}
        submitLabel="立即触发"
        onSubmit={onSubmit}
      />,
    );

    const orderInput = screen.getByLabelText(/orderNo/);
    const emailInput = screen.getByLabelText(/notifyEmail/);
    await user.type(orderInput, 'a');
    await user.type(emailInput, 'bad-email');
    await user.click(screen.getByRole('button', { name: '立即触发' }));

    expect(onSubmit).not.toHaveBeenCalled();
    expect(orderInput).toHaveAttribute('aria-invalid', 'true');
    expect(emailInput).toHaveAttribute('aria-invalid', 'true');

    await user.clear(orderInput);
    await user.type(orderInput, 'ORD-1001');
    await user.clear(emailInput);
    await user.type(emailInput, 'ops@example.com');
    await user.click(screen.getByRole('button', { name: '添加 tags' }));
    const tagInput = screen.getByLabelText(/tags \[1\]/);
    await user.type(tagInput, 'urgent');
    await user.click(screen.getByRole('button', { name: '立即触发' }));

    expect(onSubmit).toHaveBeenCalledTimes(1);
    expect(onSubmit).toHaveBeenCalledWith({
      orderNo: 'ORD-1001',
      retryLimit: 2,
      notifyEmail: 'ops@example.com',
      dryRun: false,
      tags: ['urgent'],
    });
  });

  it('支持可视化表单与原始 JSON 双向切换并拦截非法 JSON 切回', async () => {
    const user = userEvent.setup();
    render(
      <SchemaDynamicForm
        schemaJson={SAMPLE_SCHEMA}
        defaultParamsJson='{"orderNo":"ORD-99","retryLimit":4}'
        submitLabel="触发"
        onSubmit={vi.fn()}
      />,
    );

    await user.click(screen.getByRole('tab', { name: '原始 JSON' }));
    const textarea = screen.getByLabelText('原始 JSON 参数');
    expect((textarea as HTMLTextAreaElement).value).toContain('ORD-99');

    await user.clear(textarea);
    await user.type(textarea, '{{broken');
    await user.click(screen.getByRole('tab', { name: '可视化表单' }));
    expect(screen.getByRole('alert')).toHaveTextContent('JSON 语法错误');

    await user.clear(textarea);
    await user.click(textarea);
    await user.paste('{"orderNo":"ORD-888","retryLimit":5}');
    await user.click(screen.getByRole('tab', { name: '可视化表单' }));
    expect(screen.getByLabelText(/orderNo/)).toHaveValue('ORD-888');
  });

  it('超纲 Schema 自动降级至原始 JSON 模式并展示提示横幅', async () => {
    const user = userEvent.setup();
    const onSubmit = vi.fn();
    const unsupported = JSON.stringify({
      type: 'object',
      anyOf: [{ type: 'object', properties: { a: { type: 'string' } } }],
    });

    render(
      <SchemaDynamicForm
        schemaJson={unsupported}
        defaultParamsJson='{"a":"ok"}'
        submitLabel="触发"
        onSubmit={onSubmit}
      />,
    );

    expect(screen.getByText(/已自动降级为原始 JSON 模式/)).toBeInTheDocument();
    expect(screen.getByRole('tab', { name: '可视化表单' })).toBeDisabled();
    await user.click(screen.getByRole('button', { name: '触发' }));
    expect(onSubmit).toHaveBeenCalledWith({ a: 'ok' });
  });

  it('数值 enum 渲染为下拉选择框且数组 fieldset 首子元素为 legend', async () => {
    const user = userEvent.setup();
    const onSubmit = vi.fn();
    const schema = JSON.stringify({
      type: 'object',
      properties: {
        priority: { type: 'integer', enum: [1, 5, 10], default: 5 },
        tags: { type: 'array', items: { type: 'string' } },
      },
    });

    const { container } = render(
      <SchemaDynamicForm schemaJson={schema} submitLabel="提交" onSubmit={onSubmit} />,
    );

    const prioritySelect = screen.getByLabelText(/priority/);
    expect(prioritySelect.tagName).toBe('SELECT');
    await user.selectOptions(prioritySelect, '10');

    const fieldset = container.querySelector('fieldset');
    expect(fieldset?.firstElementChild?.tagName).toBe('LEGEND');

    const formTab = screen.getByRole('tab', { name: '可视化表单' });
    expect(formTab).toHaveAttribute('aria-controls');
    expect(screen.getByRole('tabpanel')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: '提交' }));
    expect(onSubmit).toHaveBeenCalledWith({ priority: 10 });
  });

  it('含联合类型或缺失 type 的单字段原地降级为任意 JSON 输入而不拖累整表单', async () => {
    const user = userEvent.setup();
    const onSubmit = vi.fn();
    const schema = JSON.stringify({
      type: 'object',
      properties: {
        url: { type: 'string', title: '目标地址' },
        expected: { title: '期望值', description: '可为字符串、数字或布尔值' },
      },
      required: ['url'],
    });

    render(
      <SchemaDynamicForm
        schemaJson={schema}
        defaultParamsJson='{"url":"https://example.com","expected":200}'
        submitLabel="触发"
        onSubmit={onSubmit}
      />,
    );

    // 整表单保持可视化模式，不出现全表单降级横幅
    expect(screen.queryByText(/已自动降级为原始 JSON 模式/)).not.toBeInTheDocument();
    expect(screen.getByRole('tab', { name: '可视化表单' })).not.toBeDisabled();
    expect(screen.getByLabelText(/目标地址/)).toHaveValue('https://example.com');
    const expectedField = screen.getByLabelText(/期望值/);
    expect(expectedField).toHaveValue('200');

    await user.clear(expectedField);
    await user.type(expectedField, 'true');
    await user.click(screen.getByRole('button', { name: '触发' }));
    expect(onSubmit).toHaveBeenCalledWith({ url: 'https://example.com', expected: true });
  });
});
