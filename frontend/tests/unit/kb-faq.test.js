import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest';
import { defineComponent, h } from 'vue';
import { flushPromises, mount } from '@vue/test-utils';
import { ElMessage, ElMessageBox } from 'element-plus';
import FaqTab from '../../src/kb/views/detail/FaqTab.vue';
import {
  citationHeadline,
  citationKey,
  citationMeta,
  isFaqCitation,
} from '../../src/utils/citations';

const apiMocks = vi.hoisted(() => ({
  faqApi: {
    list: vi.fn(),
    create: vi.fn(),
    update: vi.fn(),
    remove: vi.fn(),
  },
}));

vi.mock('../../src/kb/api', () => apiMocks);
vi.mock('element-plus', () => ({
  ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn() },
  ElMessageBox: { confirm: vi.fn() },
}));

const FAQ = {
  id: 11,
  seriesId: 7,
  question: '年假如何申请？',
  answer: '在 OA 系统提交年假申请，直属主管审批。',
  status: 'ACTIVE',
  effectiveFrom: '2026-01-01',
  effectiveTo: '2026-12-31',
  revision: 1,
  aliases: ['年假流程', '休假申请'],
  createdAt: '2026-12-01T10:00:00',
  updatedAt: '2026-12-01T10:00:00',
};

const ElButtonStub = {
  props: ['disabled', 'loading', 'type', 'size', 'text', 'round', 'plain', 'circle', 'icon'],
  emits: ['click'],
  template:
    '<button :disabled="disabled || loading" @click="$emit(\'click\')"><slot /></button>',
};
const ElInputStub = {
  props: ['modelValue', 'placeholder', 'type', 'rows', 'maxlength', 'clearable', 'showWordLimit'],
  emits: ['update:modelValue', 'clear', 'keyup'],
  template:
    '<input class="el-input-stub" :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />',
};
const ElSelectStub = {
  props: ['modelValue', 'placeholder', 'clearable', 'multiple', 'filterable', 'allowCreate'],
  emits: ['update:modelValue', 'change'],
  template:
    '<select class="el-select-stub" :value="modelValue" @change="$emit(\'update:modelValue\', $event.target.value); $emit(\'change\', $event.target.value)"><slot /></select>',
};
const ElOptionStub = {
  props: ['label', 'value'],
  template: '<option :value="value">{{ label }}</option>',
};
const ElTagStub = { template: '<span class="el-tag-stub"><slot /></span>' };
const ElDialogStub = {
  props: ['modelValue', 'title'],
  template:
    '<div v-if="modelValue" class="el-dialog-stub"><div class="dialog-title">{{ title }}</div><slot /><slot name="footer" /></div>',
};
const ElFormStub = { template: '<form><slot /></form>' };
const ElFormItemStub = { props: ['label'], template: '<div class="el-form-item-stub"><slot /></div>' };
const ElRadioGroupStub = { template: '<div><slot /></div>' };
const ElRadioStub = { template: '<span><slot /></span>' };
const ElPaginationStub = { template: '<div class="el-pagination-stub" />' };
const ElDatePickerStub = {
  props: ['modelValue', 'type', 'valueFormat', 'clearable', 'placeholder'],
  emits: ['update:modelValue'],
  template:
    '<input class="date-picker-stub" :value="modelValue || \'\'" :placeholder="placeholder" @input="$emit(\'update:modelValue\', $event.target.value)" />',
};
const ElTableColumnStub = { template: '<div />' };
const ElTableStub = defineComponent({
  props: { data: { type: Array, default: () => [] } },
  setup(props, { slots }) {
    return () => {
      const columns = slots.default ? slots.default() : [];
      const rows = props.data.flatMap((row) => {
        const cells = columns.map((column) => {
          const cellSlot = column.children && column.children.default;
          return h(
            'div',
            { class: 'el-table-cell-stub' },
            typeof cellSlot === 'function' ? cellSlot({ row }) : []
          );
        });
        return [h('div', { class: 'el-table-row-stub' }, cells)];
      });
      return h('div', { class: 'el-table-stub' }, rows);
    };
  },
});

const STUBS = {
  ElButton: ElButtonStub,
  ElInput: ElInputStub,
  ElSelect: ElSelectStub,
  ElOption: ElOptionStub,
  ElTag: ElTagStub,
  ElDialog: ElDialogStub,
  ElForm: ElFormStub,
  ElFormItem: ElFormItemStub,
  ElRadioGroup: ElRadioGroupStub,
  ElRadio: ElRadioStub,
  ElPagination: ElPaginationStub,
  ElDatePicker: ElDatePickerStub,
  ElTable: ElTableStub,
  ElTableColumn: ElTableColumnStub,
};

function mountTab(role = 'EDITOR') {
  return mount(FaqTab, {
    props: { series: { id: 7 }, role },
    global: {
      directives: { loading: {} },
      stubs: STUBS,
    },
  });
}

function buttonByText(wrapper, text) {
  return wrapper.findAll('button').find((item) => item.text() === text);
}

describe('FaqTab', () => {
  let wrapper;

  beforeEach(() => {
    vi.clearAllMocks();
    apiMocks.faqApi.list.mockResolvedValue({ items: [FAQ], total: 1, page: 1, size: 10 });
    apiMocks.faqApi.create.mockResolvedValue({ ...FAQ, id: 12 });
    apiMocks.faqApi.update.mockResolvedValue({ ...FAQ, revision: 2 });
    apiMocks.faqApi.remove.mockResolvedValue(null);
    ElMessageBox.confirm.mockResolvedValue('confirm');
  });

  afterEach(() => {
    wrapper?.unmount();
    wrapper = null;
  });

  it('加载并渲染问题、答案、别名、状态与生效期', async () => {
    wrapper = mountTab('EDITOR');
    await flushPromises();

    expect(apiMocks.faqApi.list).toHaveBeenCalledWith(7, {
      page: 1,
      size: 10,
      keyword: undefined,
      status: undefined,
    });
    const table = wrapper.find('.el-table-stub');
    expect(table.text()).toContain('年假如何申请？');
    expect(table.text()).toContain('别名：年假流程 / 休假申请');
    expect(table.text()).toContain('在 OA 系统提交年假申请');
    expect(table.text()).toContain('启用');
    expect(table.text()).toContain('2026-01-01 ~ 2026-12-31');
    expect(buttonByText(wrapper, '新建 FAQ')).toBeTruthy();
    expect(buttonByText(wrapper, '编辑')).toBeTruthy();
    expect(buttonByText(wrapper, '停用')).toBeTruthy();
    expect(buttonByText(wrapper, '删除')).toBeTruthy();
  });

  it('长期有效在无生效日期时展示', async () => {
    apiMocks.faqApi.list.mockResolvedValue({
      items: [{ ...FAQ, effectiveFrom: '', effectiveTo: '' }],
      total: 1,
      page: 1,
      size: 10,
    });
    wrapper = mountTab('READER');
    await flushPromises();

    expect(wrapper.find('.el-table-stub').text()).toContain('长期有效');
  });

  it('READER 不显示新建与行内写操作', async () => {
    wrapper = mountTab('READER');
    await flushPromises();

    expect(buttonByText(wrapper, '新建 FAQ')).toBeUndefined();
    expect(buttonByText(wrapper, '编辑')).toBeUndefined();
    expect(buttonByText(wrapper, '停用')).toBeUndefined();
    expect(buttonByText(wrapper, '删除')).toBeUndefined();
  });

  it('筛选条件变化后从第一页重新查询', async () => {
    wrapper = mountTab('EDITOR');
    await flushPromises();

    await wrapper.find('.filter-keyword').setValue('年假');
    await buttonByText(wrapper, '查询').trigger('click');
    await flushPromises();

    expect(apiMocks.faqApi.list).toHaveBeenLastCalledWith(7, {
      page: 1,
      size: 10,
      keyword: '年假',
      status: undefined,
    });
  });

  it('新建校验空值、日期顺序并按契约提交裁剪后的 payload', async () => {
    wrapper = mountTab('EDITOR');
    await flushPromises();

    await buttonByText(wrapper, '新建 FAQ').trigger('click');
    expect(wrapper.find('.el-dialog-stub').exists()).toBe(true);

    await buttonByText(wrapper, '保存').trigger('click');
    expect(ElMessage.warning).toHaveBeenCalledWith('请输入问题');
    expect(apiMocks.faqApi.create).not.toHaveBeenCalled();

    const inputs = wrapper.findAll('.el-dialog-stub .el-input-stub');
    await inputs[0].setValue('  年假如何申请？  ');
    await inputs[1].setValue('  在 OA 提交。  ');
    const pickers = wrapper.findAll('.date-picker-stub');
    await pickers[0].setValue('2026-12-20');
    await pickers[1].setValue('2026-12-01');
    await buttonByText(wrapper, '保存').trigger('click');
    expect(ElMessage.warning).toHaveBeenCalledWith('生效开始日期不能晚于结束日期');
    expect(apiMocks.faqApi.create).not.toHaveBeenCalled();

    await pickers[1].setValue('2026-12-31');
    await buttonByText(wrapper, '保存').trigger('click');
    await flushPromises();

    expect(apiMocks.faqApi.create).toHaveBeenCalledWith(
      7,
      {
        question: '年假如何申请？',
        answer: '在 OA 提交。',
        status: 'ACTIVE',
        effectiveFrom: '2026-12-20',
        effectiveTo: '2026-12-31',
        aliases: [],
      },
      { silent: true }
    );
    expect(ElMessage.success).toHaveBeenCalledWith('FAQ 已创建');
    expect(apiMocks.faqApi.list).toHaveBeenCalledTimes(2);
  });

  it('编辑提交携带当前 revision，409 时提示版本冲突并刷新列表', async () => {
    apiMocks.faqApi.update.mockRejectedValue({
      status: 409,
      data: { currentRevision: 3 },
      message: 'FAQ 已被修改',
    });
    wrapper = mountTab('EDITOR');
    await flushPromises();

    await buttonByText(wrapper, '编辑').trigger('click');
    expect(wrapper.find('.dialog-title').text()).toBe('编辑 FAQ');
    await buttonByText(wrapper, '保存').trigger('click');
    await flushPromises();

    expect(apiMocks.faqApi.update).toHaveBeenCalledWith(
      7,
      11,
      1,
      {
        question: FAQ.question,
        answer: FAQ.answer,
        status: 'ACTIVE',
        effectiveFrom: FAQ.effectiveFrom,
        effectiveTo: FAQ.effectiveTo,
        aliases: FAQ.aliases,
      },
      { silent: true }
    );
    expect(ElMessage.warning).toHaveBeenCalledWith(
      'FAQ 已被其他用户修改（当前版本 v3），列表已刷新'
    );
    expect(wrapper.find('.el-dialog-stub').exists()).toBe(false);
    expect(apiMocks.faqApi.list).toHaveBeenCalledTimes(2);
  });

  it('停用切换携带字段与 revision，成功后提示并刷新', async () => {
    wrapper = mountTab('EDITOR');
    await flushPromises();

    await buttonByText(wrapper, '停用').trigger('click');
    await flushPromises();

    expect(apiMocks.faqApi.update).toHaveBeenCalledWith(
      7,
      11,
      1,
      {
        question: FAQ.question,
        answer: FAQ.answer,
        status: 'DISABLED',
        effectiveFrom: FAQ.effectiveFrom,
        effectiveTo: FAQ.effectiveTo,
        aliases: FAQ.aliases,
      },
      { silent: true }
    );
    expect(ElMessage.success).toHaveBeenCalledWith('FAQ 已停用');
    expect(apiMocks.faqApi.list).toHaveBeenCalledTimes(2);
  });

  it('删除确认后携带 revision 调用删除', async () => {
    wrapper = mountTab('EDITOR');
    await flushPromises();

    await buttonByText(wrapper, '删除').trigger('click');
    await flushPromises();

    expect(ElMessageBox.confirm).toHaveBeenCalled();
    expect(apiMocks.faqApi.remove).toHaveBeenCalledWith(7, 11, 1, { silent: true });
    expect(ElMessage.success).toHaveBeenCalledWith('FAQ 已删除');
    expect(apiMocks.faqApi.list).toHaveBeenCalledTimes(2);
  });

  it('取消删除时不调用接口', async () => {
    ElMessageBox.confirm.mockRejectedValue(new Error('cancel'));
    wrapper = mountTab('EDITOR');
    await flushPromises();

    await buttonByText(wrapper, '删除').trigger('click');
    await flushPromises();

    expect(apiMocks.faqApi.remove).not.toHaveBeenCalled();
  });
});

describe('FAQ 引用辅助函数', () => {
  const faqCitation = {
    source_type: 'FAQ',
    faq_id: 11,
    series_id: 7,
    series_name: '人事制度库',
    title_path: '年假如何申请？',
  };
  const docCitation = {
    source_type: 'DOCUMENT',
    faq_id: 0,
    series_id: 7,
    series_name: '人事制度库',
    document_id: 3,
    document_name: '员工手册.pdf',
    chunk_id: 5,
    page_no: 2,
    title_path: '休假',
    chunk_seq: 5,
  };

  it('识别 FAQ 引用（source_type 或 faq_id）', () => {
    expect(isFaqCitation(faqCitation)).toBe(true);
    expect(isFaqCitation({ faq_id: 2 })).toBe(true);
    expect(isFaqCitation(docCitation)).toBe(false);
    expect(isFaqCitation(null)).toBe(false);
  });

  it('FAQ 与文档引用使用不同 key 避免冲突', () => {
    expect(citationKey(faqCitation)).toBe('7-faq-11');
    expect(citationKey(docCitation)).toBe('7-5');
  });

  it('FAQ 引用元信息与标题突出标准答案', () => {
    expect(citationMeta(faqCitation)).toBe('FAQ #11');
    expect(citationHeadline(faqCitation)).toBe('人事制度库 › FAQ 标准答案 › 年假如何申请？');
    expect(citationMeta(docCitation)).toBe('第 2 页 · 休假 · 分块 #5');
    expect(citationHeadline(docCitation)).toBe('人事制度库 › 员工手册.pdf › 第 2 页 › 休假 › 分块 #5');
  });
});
