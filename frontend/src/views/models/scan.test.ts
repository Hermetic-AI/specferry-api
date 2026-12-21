import { expect, it } from 'vitest'
import { scan } from './scan'
import { inferSchema } from './schema'
it('Spring MVC + DTO', () => {
  const r = scan([
    {
      name: 'Api.java',
      text: '@RestController @RequestMapping("/api") class Api { /** 查询 */ @GetMapping("/users/{id}") public User find(){} } class User { /** 姓名 */ private String name; }',
    },
  ])
  expect(r.apis[0]).toMatchObject({ path: '/api/users/{id}', summary: '查询' })
  expect(r.models.get('User')).toMatchObject({ properties: { name: { description: '姓名' } } })
  expect(r.refs.has('User')).toBe(true)
})
it('FastAPI and Pydantic', () => {
  const r = scan([
    {
      name: 'api.py',
      text: `class User(BaseModel):
    name: str = Field(description="姓名")

@app.post("/users", response_model=User)
def create(user: User):
    """创建用户"""
    return user`,
    },
  ])
  expect(r.apis[0]).toMatchObject({
    path: '/users',
    summary: '创建用户',
    contract: {
      requestBody: {
        content: { 'application/json': { schema: { $ref: '#/components/schemas/User' } } },
      },
    },
  })
  expect(r.models.get('User')).toMatchObject({
    properties: { name: { type: 'string', description: '姓名' } },
  })
})
it('omits values and uncertain array types', () => {
  expect(inferSchema({ secret: 'abc', mixed: [1, '2'] })).toEqual({
    type: 'object',
    properties: { secret: { type: 'string' }, mixed: { type: 'array', items: {} } },
  })
})

it('reads literal Spring RequestMapping methods and skips unresolved prefixes', () => {
  const r = scan([
    {
      name: 'Travel.java',
      text: `@RequestMapping(value="/portal/general") class TravelController {
 @RequestMapping(value="/getToken",method=RequestMethod.POST,produces=MediaType.APPLICATION_JSON_VALUE)
 public TokenResponse token(@RequestBody TokenRequest request){}
 @RequestMapping("/unspecified") public String other(){}
 }
 @RequestMapping(Paths.BASE) class OtherController { @GetMapping("/test") public String test(){} }`,
    },
  ])
  expect(r.apis).toHaveLength(1)
  expect(r.apis[0]).toMatchObject({ method: 'POST', path: '/portal/general/getToken' })
  expect([...r.refs].sort()).toEqual(['TokenRequest', 'TokenResponse'])
  expect(r.warnings).toHaveLength(2)
})
