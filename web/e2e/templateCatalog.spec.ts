import { expect, test } from '@playwright/test'
import catalog from '../../server/src/main/resources/template-catalog.json' with { type: 'json' }
import { toggleLanguage } from '../src/i18n'
import { taskContent, templateContent, templateName, taskTitle } from '../src/localizedContent'
import type { Template } from '../src/relay'

test('the API and console use the same bilingual catalog and preserve custom snapshots', async ({ request }) => {
  const response = await request.get('/api/templates')
  expect(response.ok()).toBe(true)
  const templates: Template[] = await response.json()
  expect(templates.map(row => row.id)).toEqual(catalog.map(row => row.id))
  const before = structuredClone(templates)
  for (const item of templates) {
    expect(templateName(item)).toBe(item.name)
    expect(templateContent(item)).toBe(item.content)
  }
  toggleLanguage()
  try {
    for (const item of templates) {
      const { nameEn, contentEn, ...source } = catalog.find(row => row.id === item.id)!
      expect(item).toEqual({ dateVariable: null, ...source })
      expect(templateName(item)).toBe(nameEn)
      expect(templateContent(item)).toBe(contentEn)
      const base = { templateId: item.id, channel: item.channel, content: item.content }
      expect(taskContent(base)).toBe(contentEn)
      expect(taskContent({ ...base, templateVersion: 99 })).toBe(item.content)
      expect(taskContent({ ...base, templateId: 'custom' })).toBe(item.content)
      expect(taskTitle({ id: 'custom', title: item.name })).toBe(item.name)
      const custom = { ...item, name: item.name + '（自定义）', content: item.content + '请勿转发。' }
      expect(templateName(custom)).toBe(custom.name)
      expect(templateContent(custom)).toBe(custom.content)
      expect(taskContent({ ...base, content: custom.content })).toBe(custom.content)

      const field = item.dateVariable
      if (!field) continue
      const date = '2099-12-31'
      const content = item.content + field.label + '：' + date + '。'
      const dated = { ...base, content, templateVersion: item.version, variables: { [field.key]: date } }
      expect(taskContent(dated)).toBe(contentEn + (item.id === 'event' ? ' Event date ' : ' Survey deadline ') + date + '.')
      expect(taskContent({ ...dated, templateVersion: 1 })).toBe(content)
      expect(taskContent({ ...dated, variables: { [field.key]: '2099-01-01' } })).toBe(content)
      expect(taskContent({ ...dated, content: content + '备注' })).toBe(content + '备注')
    }
  } finally {
    toggleLanguage()
  }
  expect(templates).toEqual(before)
})
