/**
 * HttpJobParamsEditor React 组件交互回归单测：验证中间态编辑防回弹、空 URL 下添加行保留、
 * 表单 ↔ 原始 JSON 双向无损转换及明文密钥实时提示。
 *
 * @author Ateng
 * @since 2026-12-30
 */
import { useState } from 'react';
import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it } from 'vitest';
import { HttpJobParamsEditor } from './HttpJobParamsEditor';

function ControlledHost({ initialValue = '' }: { initialValue?: string }) {
  const [val, setVal] = useState(initialValue);
  return (
    <div>
      <HttpJobParamsEditor value={val} onChange={setVal} />
      <output data-testid="emitted-json">{val}</output>
    </div>
  );
}

describe('HttpJobParamsEditor 组件交互与双向转换', () => {
  it('空 URL 下新增 Header 行不丢失，且状态码下限支持退格改写而不回弹', async () => {
    const user = userEvent.setup();
    render(<ControlledHost initialValue="" />);

    // 1. URL 为空时添加 Header 行，输入框必须保留
    await user.click(screen.getByRole('button', { name: '添加 Header' }));
    const headerKeyInput = screen.getByLabelText('请求头名称 1');
    const headerValInput = screen.getByLabelText('请求头值 1');
    expect(headerKeyInput).toBeInTheDocument();

    await user.type(headerKeyInput, 'Authorization');
    await user.type(headerValInput, 'Bearer plain-secret');
    expect(screen.getByRole('alert')).toHaveTextContent('疑似包含明文凭证');

    await user.clear(headerValInput);
    await user.click(headerValInput);
    await user.paste('Bearer ${ATENG_JOB_HTTP_SECRET_API_TOKEN}');
    expect(screen.queryByText(/疑似包含明文凭证/)).not.toBeInTheDocument();
    expect(screen.getByRole('note')).toHaveTextContent('ATENG_JOB_HTTP_SECRET_');

    // 2. 退格改写默认状态码下限 200 -> 201，不因中间态 "20" 被重置回 200
    const statusMin = screen.getByLabelText('期望状态码下限') as HTMLInputElement;
    await user.clear(statusMin);
    await user.type(statusMin, '201');
    expect(statusMin.value).toBe('201');
  });

  it('支持原始 JSON 反向编辑同步回结构化表单并保留 maxRedirects 字段', async () => {
    const user = userEvent.setup();
    render(
      <ControlledHost
        initialValue={JSON.stringify({
          url: 'https://api.example.com/v1/ping',
          method: 'GET',
        })}
      />,
    );

    await user.click(screen.getByRole('tab', { name: '原始 JSON' }));
    const rawArea = screen.getByLabelText('HttpJob 原始 JSON 配置') as HTMLTextAreaElement;
    const updatedJson = JSON.stringify({
      url: 'https://api.example.com/v2/sync',
      method: 'POST',
      maxRedirects: 3,
      expectedStatusMin: 200,
      expectedStatusMax: 204,
      assertions: [{ path: '$.code', operator: '==', expected: '0' }],
    });
    await user.clear(rawArea);
    await user.click(rawArea);
    await user.paste(updatedJson);

    await user.click(screen.getByRole('tab', { name: 'HTTP 结构化表单' }));
    expect((screen.getByLabelText(/目标 URL/) as HTMLInputElement).value).toBe(
      'https://api.example.com/v2/sync',
    );
    expect((screen.getByLabelText('HTTP 方法') as HTMLSelectElement).value).toBe('POST');
    expect((screen.getByLabelText('最大跳数') as HTMLInputElement).value).toBe('3');
    expect((screen.getByLabelText('期望状态码上限') as HTMLInputElement).value).toBe('204');
    // 字符串 "0" 在表单输入框保留引号防止类型退化
    expect((screen.getByLabelText('断言期望值 1') as HTMLInputElement).value).toBe('"0"');
  });
});
