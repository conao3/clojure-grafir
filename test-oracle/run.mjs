import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import {
  GraphQLSchema,
  GraphQLObjectType,
  GraphQLInterfaceType,
  GraphQLUnionType,
  GraphQLEnumType,
  GraphQLInputObjectType,
  GraphQLScalarType,
  GraphQLNonNull,
  GraphQLList,
  GraphQLID,
  GraphQLInt,
  GraphQLBoolean,
  GraphQLString,
  GraphQLDirective,
  DirectiveLocation,
  specifiedDirectives,
  GraphQLError,
  Kind,
  graphqlSync,
} from 'graphql';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const repoRoot = path.resolve(__dirname, '..');

const ISO_DATE_RE = /^\d{4}-\d{2}-\d{2}$/;

function validDateStr(v) {
  return typeof v === 'string' && ISO_DATE_RE.test(v);
}

const usersData = {
  'u-alice': {
    __typename: 'User',
    id: 'u-alice',
    name: 'Alice',
    role: 'ADMIN',
    nickname: 'ali',
    joinedOn: '2026-01-15',
    friendIds: ['u-bob'],
    strictTag: 'ok-alice',
    brokenBox: { mustExist: null },
  },
  'u-bob': {
    __typename: 'User',
    id: 'u-bob',
    name: 'Bob',
    role: 'EDITOR',
    nickname: null,
    joinedOn: '2026-02-20',
    friendIds: [],
    strictTag: 'ok-bob',
    brokenBox: { mustExist: 'fine' },
  },
  'u-broken': {
    __typename: 'User',
    id: 'u-broken',
    name: 'Broken',
    role: 'MEMBER',
    nickname: null,
    joinedOn: '2026-03-01',
    friendIds: [],
    strictTag: null,
    brokenBox: null,
  },
};

const orderedUsers = [usersData['u-alice'], usersData['u-bob']];

const articlesData = {
  'a-1': {
    __typename: 'Article',
    id: 'a-1',
    title: 'GraphQL Differential Testing',
    authorId: 'u-alice',
    publishedOn: '2026-09-01',
    tags: ['graphql', 'clojure'],
  },
};

const petsData = [
  { __typename: 'Dog', name: 'Rex', ownerId: 'u-alice', toy: { mustExist: 'squeaker', oldLabel: 'bone' } },
  { __typename: 'Cat', name: 'Mittens', ownerId: 'u-bob', vetId: 'u-alice' },
];

let mutationCounter = 0;

const DateScalar = new GraphQLScalarType({
  name: 'Date',
  serialize(v) {
    if (validDateStr(v)) return v;
    throw new GraphQLError('Invalid Date output');
  },
  parseValue(v) {
    if (validDateStr(v)) return v;
    throw new GraphQLError('Invalid Date value');
  },
  parseLiteral(ast) {
    if (ast.kind === Kind.STRING && validDateStr(ast.value)) {
      return ast.value;
    }
    throw new GraphQLError('Invalid Date literal');
  },
});

const RoleEnum = new GraphQLEnumType({
  name: 'Role',
  values: {
    ADMIN: { value: 'ADMIN' },
    EDITOR: { value: 'EDITOR' },
    MEMBER: { value: 'MEMBER' },
    GUEST: { value: 'GUEST', deprecationReason: 'No guest role' },
  },
});

const NodeInterface = new GraphQLInterfaceType({
  name: 'Node',
  fields: {
    id: { type: new GraphQLNonNull(GraphQLID) },
  },
});

const NamedInterface = new GraphQLInterfaceType({
  name: 'Named',
  fields: {
    name: { type: new GraphQLNonNull(GraphQLString) },
  },
});

const BrokenBoxType = new GraphQLObjectType({
  name: 'BrokenBox',
  fields: {
    mustExist: {
      type: new GraphQLNonNull(GraphQLString),
      args: {
        legacy: { type: GraphQLBoolean, deprecationReason: 'Unused' },
        mode: { type: GraphQLString },
      },
    },
    oldLabel: {
      type: GraphQLString,
      deprecationReason: 'Use mustExist',
    },
  },
});

const UserType = new GraphQLObjectType({
  name: 'User',
  interfaces: [NamedInterface, NodeInterface],
  fields: () => ({
    id: { type: new GraphQLNonNull(GraphQLID) },
    name: { type: new GraphQLNonNull(GraphQLString) },
    role: { type: new GraphQLNonNull(RoleEnum) },
    nickname: { type: GraphQLString },
    joinedOn: { type: DateScalar },
    friends: {
      type: new GraphQLNonNull(new GraphQLList(new GraphQLNonNull(UserType))),
      resolve: (u) => u.friendIds.map((fid) => usersData[fid]),
    },
    nullableFriends: {
      type: new GraphQLList(new GraphQLNonNull(UserType)),
      resolve: (u) => u.friendIds.map((fid) => usersData[fid]),
    },
    strictTag: { type: new GraphQLNonNull(GraphQLString) },
    brokenBox: { type: BrokenBoxType },
  }),
});

const ArticleType = new GraphQLObjectType({
  name: 'Article',
  interfaces: [NodeInterface],
  fields: () => ({
    id: { type: new GraphQLNonNull(GraphQLID) },
    title: { type: new GraphQLNonNull(GraphQLString) },
    author: {
      type: new GraphQLNonNull(UserType),
      resolve: (a) => usersData[a.authorId],
    },
    publishedOn: { type: DateScalar },
    tags: { type: new GraphQLNonNull(new GraphQLList(new GraphQLNonNull(GraphQLString))) },
  }),
});

const SearchResultUnion = new GraphQLUnionType({
  name: 'SearchResult',
  types: [UserType, ArticleType],
});

const PetInterface = new GraphQLInterfaceType({
  name: 'Pet',
  fields: () => ({
    name: { type: new GraphQLNonNull(GraphQLString) },
    owner: { type: new GraphQLNonNull(UserType) },
  }),
});

const DogType = new GraphQLObjectType({
  name: 'Dog',
  interfaces: [PetInterface],
  fields: () => ({
    name: { type: new GraphQLNonNull(GraphQLString) },
    owner: {
      type: new GraphQLNonNull(UserType),
      resolve: (p) => usersData[p.ownerId],
    },
    toy: { type: BrokenBoxType },
  }),
});

const CatType = new GraphQLObjectType({
  name: 'Cat',
  interfaces: [PetInterface],
  fields: () => ({
    name: { type: new GraphQLNonNull(GraphQLString) },
    owner: {
      type: new GraphQLNonNull(UserType),
      resolve: (p) => usersData[p.ownerId],
    },
    vet: {
      type: UserType,
      resolve: (p) => (p.vetId ? usersData[p.vetId] : null),
    },
  }),
});

const UserFilterInput = new GraphQLInputObjectType({
  name: 'UserFilter',
  fields: {
    joinedAfter: { type: DateScalar },
    legacyFlag: { type: GraphQLBoolean, deprecationReason: 'Removed' },
    minNameLen: { type: GraphQLInt, defaultValue: 0 },
    role: { type: RoleEnum },
  },
});

const UserLookupInput = new GraphQLInputObjectType({
  name: 'UserLookup',
  isOneOf: true,
  fields: {
    id: { type: GraphQLID },
    name: { type: GraphQLString },
  },
});

const MutationResultType = new GraphQLObjectType({
  name: 'MutationResult',
  fields: {
    counter: { type: new GraphQLNonNull(GraphQLInt) },
    label: { type: new GraphQLNonNull(GraphQLString) },
    step: { type: new GraphQLNonNull(GraphQLInt) },
  },
});

const QueryType = new GraphQLObjectType({
  name: 'Query',
  fields: {
    boomListItem: {
      type: new GraphQLList(new GraphQLNonNull(GraphQLString)),
      resolve: () => ['ok', null, 'after'],
    },
    boomNonNullListItem: {
      type: new GraphQLNonNull(new GraphQLList(new GraphQLNonNull(GraphQLString))),
      resolve: () => ['ok', null],
    },
    boomNullable: {
      type: GraphQLString,
      resolve: () => {
        throw new GraphQLError('Boom nullable');
      },
    },
    boomRoot: {
      type: new GraphQLNonNull(GraphQLString),
      resolve: () => null,
    },
    deepBubble: {
      type: UserType,
      resolve: () => usersData['u-alice'],
    },
    echoDate: {
      type: new GraphQLNonNull(DateScalar),
      args: { d: { type: new GraphQLNonNull(DateScalar) } },
      resolve: (_, { d }) => d,
    },
    echoInt: {
      type: new GraphQLNonNull(GraphQLInt),
      args: { n: { type: new GraphQLNonNull(GraphQLInt) } },
      resolve: (_, { n }) => n,
    },
    echoList: {
      type: new GraphQLList(new GraphQLNonNull(GraphQLString)),
      args: { xs: { type: new GraphQLList(new GraphQLNonNull(GraphQLString)) } },
      resolve: (_, { xs }) => xs ?? null,
    },
    lookupUser: {
      type: UserType,
      args: { by: { type: new GraphQLNonNull(UserLookupInput) } },
      resolve: (_, { by }) => {
        if (by.id !== undefined) return usersData[String(by.id)] ?? null;
        if (by.name !== undefined) return orderedUsers.find((u) => u.name === by.name) ?? null;
        return null;
      },
    },
    nestedBubble: {
      type: UserType,
      resolve: () => usersData['u-broken'],
    },
    node: {
      type: NodeInterface,
      args: { id: { type: new GraphQLNonNull(GraphQLID) } },
      resolve: (_, { id }) => usersData[String(id)] ?? articlesData[String(id)] ?? null,
    },
    pets: {
      type: new GraphQLNonNull(new GraphQLList(new GraphQLNonNull(PetInterface))),
      resolve: () => petsData,
    },
    ping: {
      type: new GraphQLNonNull(GraphQLString),
      resolve: () => 'pong',
    },
    search: {
      type: new GraphQLNonNull(new GraphQLList(new GraphQLNonNull(SearchResultUnion))),
      args: { term: { type: new GraphQLNonNull(GraphQLString) } },
      resolve: (_, { term }) => {
        const t = term.toLowerCase();
        const us = orderedUsers.filter((u) => u.name.toLowerCase().includes(t));
        const as = Object.values(articlesData).filter((a) => a.title.toLowerCase().includes(t));
        return [...us, ...as];
      },
    },
    user: {
      type: UserType,
      args: { id: { type: new GraphQLNonNull(GraphQLID) } },
      resolve: (_, { id }) => usersData[String(id)] ?? null,
    },
    users: {
      type: new GraphQLNonNull(new GraphQLList(new GraphQLNonNull(UserType))),
      args: {
        filter: { type: UserFilterInput },
        limit: { type: GraphQLInt, defaultValue: 10 },
      },
      resolve: (_, { filter, limit }) => {
        let res = orderedUsers;
        if (filter?.role) {
          res = res.filter((u) => u.role === filter.role);
        }
        const minLen = filter?.minNameLen ?? 0;
        if (minLen > 0) {
          res = res.filter((u) => u.name.length >= minLen);
        }
        if (filter?.joinedAfter) {
          res = res.filter((u) => u.joinedOn > filter.joinedAfter);
        }
        return res.slice(0, limit ?? 10);
      },
    },
  },
});

const MutationType = new GraphQLObjectType({
  name: 'Mutation',
  fields: {
    brokenStep: {
      type: new GraphQLNonNull(MutationResultType),
      resolve: () => {
        mutationCounter += 1;
        return { step: mutationCounter, label: null, counter: mutationCounter };
      },
    },
    failStep: {
      type: MutationResultType,
      args: { label: { type: new GraphQLNonNull(GraphQLString) } },
      resolve: (_, { label }) => {
        mutationCounter += 1;
        throw new GraphQLError(`Failed step: ${label}`);
      },
    },
    recordStep: {
      type: new GraphQLNonNull(MutationResultType),
      args: { label: { type: new GraphQLNonNull(GraphQLString) } },
      resolve: (_, { label }) => {
        mutationCounter += 1;
        return { step: mutationCounter, label, counter: mutationCounter };
      },
    },
  },
});

const TagDirective = new GraphQLDirective({
  name: 'tag',
  locations: [
    DirectiveLocation.QUERY,
    DirectiveLocation.FIELD,
    DirectiveLocation.FRAGMENT_SPREAD,
    DirectiveLocation.INLINE_FRAGMENT,
    DirectiveLocation.FRAGMENT_DEFINITION,
  ],
  args: {
    name: { type: new GraphQLNonNull(GraphQLString) },
  },
  isRepeatable: true,
});

const schema = new GraphQLSchema({
  query: QueryType,
  mutation: MutationType,
  types: [DogType, CatType],
  directives: [...specifiedDirectives, TagDirective],
});

const testCases = [
  // =========================================================================
  // Category A: Valid Queries
  // =========================================================================
  {
    id: 'valid-basic-scalar',
    kind: 'valid',
    query: '{ ping }',
  },
  {
    id: 'valid-nested-objects-and-lists',
    kind: 'valid',
    query: '{ users { id name role nickname joinedOn friends { id name } } }',
  },
  {
    id: 'valid-aliases-and-repeated-fields',
    kind: 'valid',
    query: '{ a: user(id: "u-alice") { uid: id uname: name } b: user(id: "u-bob") { uid: id uname: name } }',
  },
  {
    id: 'valid-variables-with-defaults',
    kind: 'valid',
    query: 'query GetUsers($lim: Int = 1, $role: Role) { users(limit: $lim, filter: { role: $role }) { id name role } }',
    variables: {},
  },
  {
    id: 'valid-variables-override-defaults',
    kind: 'valid',
    query: 'query GetUsers($lim: Int = 1, $role: Role) { users(limit: $lim, filter: { role: $role }) { id name role } }',
    variables: { lim: 5, role: 'EDITOR' },
  },
  {
    id: 'valid-input-object-default-field',
    kind: 'valid',
    query: '{ users(filter: { minNameLen: 4 }) { id name } }',
  },
  {
    id: 'valid-named-fragments',
    kind: 'valid',
    query: 'query { user(id: "u-alice") { ...UserFields } } fragment UserFields on User { id name nickname role }',
  },
  {
    id: 'valid-inline-fragments-interface-user',
    kind: 'valid',
    query: '{ node(id: "u-alice") { id ... on Named { name } ... on User { role } ... on Article { title } } }',
  },
  {
    id: 'valid-inline-fragments-interface-article',
    kind: 'valid',
    query: '{ node(id: "a-1") { id ... on User { role } ... on Article { title publishedOn author { name } } } }',
  },
  {
    id: 'valid-union-inline-and-named-fragments',
    kind: 'valid',
    query: '{ search(term: "a") { __typename ... on User { id name } ...ArticleFrag } } fragment ArticleFrag on Article { id title tags }',
  },
  {
    id: 'valid-directives-include-false-skip-false',
    kind: 'valid',
    query: 'query($inc: Boolean!, $skp: Boolean!) { user(id: "u-alice") { id name @include(if: $inc) nickname @skip(if: $skp) } }',
    variables: { inc: false, skp: false },
  },
  {
    id: 'valid-directives-include-true-skip-true',
    kind: 'valid',
    query: 'query($inc: Boolean!, $skp: Boolean!) { user(id: "u-alice") { id name @include(if: $inc) nickname @skip(if: $skp) } }',
    variables: { inc: true, skp: true },
  },
  {
    id: 'valid-directives-on-inline-fragment',
    kind: 'valid',
    query: 'query($inc: Boolean!) { user(id: "u-alice") { id ... @include(if: $inc) { name role } } }',
    variables: { inc: false },
  },
  {
    id: 'valid-custom-scalar-literal-and-variable',
    kind: 'valid',
    query: 'query($d: Date!) { a: echoDate(d: "2026-09-01") b: echoDate(d: $d) }',
    variables: { d: '2026-12-25' },
  },
  {
    id: 'valid-oneof-literal',
    kind: 'valid',
    query: '{ lookupUser(by: { id: "u-alice" }) { id name } }',
  },
  {
    id: 'valid-oneof-variable',
    kind: 'valid',
    query: 'query($by: UserLookup!) { lookupUser(by: $by) { id name } }',
    variables: { by: { name: 'Bob' } },
  },
  {
    id: 'valid-introspection-typename',
    kind: 'valid',
    query: '{ __typename user(id: "u-alice") { __typename id } }',
  },
  {
    id: 'valid-introspection-schema-and-type',
    kind: 'valid',
    query: '{ __schema { queryType { name } mutationType { name } } __type(name: "Role") { name kind enumValues { name } } }',
  },
  {
    id: 'introspection-include-deprecated',
    kind: 'valid',
    query: '{ boxDefault: __type(name: "BrokenBox") { fields { name args { name } } } boxAll: __type(name: "BrokenBox") { fields(includeDeprecated: true) { name isDeprecated deprecationReason args(includeDeprecated: true) { name isDeprecated deprecationReason } } } roleDefault: __type(name: "Role") { enumValues { name } } roleAll: __type(name: "Role") { enumValues(includeDeprecated: true) { name isDeprecated deprecationReason } } filterDefault: __type(name: "UserFilter") { inputFields { name } } filterAll: __type(name: "UserFilter") { inputFields(includeDeprecated: true) { name isDeprecated deprecationReason } } }',
  },
  {
    id: 'introspection-include-deprecated-arg-type',
    kind: 'valid',
    unordered: true,
    query: '{ type: __type(name: "__Type") { fields { name args { name defaultValue type { kind name ofType { kind name } } } } } field: __type(name: "__Field") { fields { name args { name defaultValue type { kind name ofType { kind name } } } } } }',
  },
  {
    id: 'introspection-include-deprecated-null-literal',
    kind: 'invalid',
    query: '{ __type(name: "User") { fields(includeDeprecated: null) { name } } }',
  },
  {
    id: 'introspection-nested-type-fields',
    kind: 'valid',
    query: '{ __schema { queryType { name fields { name } } mutationType { name fields { name type { kind name fields { name } ofType { kind name fields { name } } } } } } __type(name: "User") { interfaces { name fields { name } } } }',
  },
  {
    id: 'valid-single-item-to-list-coercion',
    kind: 'valid',
    query: '{ echoList(xs: "solo") }',
  },
  {
    id: 'valid-operation-name-selection',
    kind: 'valid',
    query: 'query First { ping } query Second { user(id: "u-bob") { id name } }',
    operationName: 'Second',
  },
  {
    id: 'valid-description-on-executable-definition',
    kind: 'valid',
    query: '"Operation description (GraphQL Sep 2026)" query DescribedOp { ping }',
  },
  {
    id: 'valid-description-on-fragment-definition',
    kind: 'valid',
    query: '"Fragment description (GraphQL Sep 2026)" fragment UserDesc on User { id name } query { user(id: "u-alice") { ...UserDesc } }',
  },
  {
    id: 'valid-empty-selection-set',
    kind: 'valid',
    query: '{ user(id: "u-alice") {} }',
  },
  {
    id: 'valid-heterogeneous-composite-subselection-merge',
    kind: 'valid',
    query: '{ pets { name ... on Dog { extra: toy { label: mustExist } } ... on Cat { extra: vet { label: name } } } }',
  },

  // =========================================================================
  // Category B: Invalid Queries (both engines must reject with errors)
  // =========================================================================
  {
    id: 'invalid-heterogeneous-composite-subselection-type-conflict',
    kind: 'invalid',
    query: '{ pets { ... on Dog { extra: toy { conflict: oldLabel } } ... on Cat { extra: vet { conflict: role } } } }',
  },
  {
    id: 'invalid-syntax-unclosed-brace',
    kind: 'invalid',
    query: '{ ping',
  },
  {
    id: 'invalid-unknown-field',
    kind: 'invalid',
    query: '{ doesNotExist }',
  },
  {
    id: 'invalid-fragment-cycle',
    kind: 'invalid',
    query: 'query { user(id: "u-alice") { ...A } } fragment A on User { ...B } fragment B on User { ...A }',
  },
  {
    id: 'invalid-missing-required-arg',
    kind: 'invalid',
    query: '{ user { id } }',
  },
  {
    id: 'invalid-arg-type-mismatch',
    kind: 'invalid',
    query: '{ echoInt(n: "not-an-int") }',
  },
  {
    id: 'invalid-overlapping-field-merge-conflict',
    kind: 'invalid',
    query: '{ user(id: "u-alice") { x: id x: name } }',
  },
  {
    id: 'invalid-unused-fragment',
    kind: 'invalid',
    query: 'query { ping } fragment Unused on User { id }',
  },
  {
    id: 'invalid-oneof-zero-fields-literal',
    kind: 'invalid',
    query: '{ lookupUser(by: {}) { id } }',
  },
  {
    id: 'invalid-oneof-two-fields-literal',
    kind: 'invalid',
    query: '{ lookupUser(by: { id: "u-alice", name: "Alice" }) { id } }',
  },
  {
    id: 'invalid-oneof-null-field-literal',
    kind: 'invalid',
    query: '{ lookupUser(by: { id: null }) { id } }',
  },
  {
    id: 'invalid-oneof-two-fields-variable',
    kind: 'invalid',
    query: 'query($by: UserLookup!) { lookupUser(by: $by) { id } }',
    variables: { by: { id: 'u-alice', name: 'Alice' } },
  },
  {
    id: 'invalid-oneof-zero-fields-variable',
    kind: 'invalid',
    query: 'query($by: UserLookup!) { lookupUser(by: $by) { id } }',
    variables: { by: {} },
  },
  {
    id: 'invalid-oneof-null-field-variable',
    kind: 'invalid',
    query: 'query($by: UserLookup!) { lookupUser(by: $by) { id } }',
    variables: { by: { id: null } },
  },
  {
    id: 'invalid-undefined-variable',
    kind: 'invalid',
    query: 'query { echoInt(n: $missing) }',
  },
  {
    id: 'invalid-int32-negative-overflow-literal',
    kind: 'invalid',
    query: '{ echoInt(n: -2147483649) }',
  },
  {
    id: 'invalid-variable-coercion-type',
    kind: 'invalid',
    query: 'query($n: Int!) { echoInt(n: $n) }',
    variables: { n: 'oops' },
  },
  {
    id: 'invalid-missing-required-variable',
    kind: 'invalid',
    query: 'query($n: Int!) { echoInt(n: $n) }',
    variables: {},
  },
  {
    id: 'invalid-int32-out-of-range-literal',
    kind: 'invalid',
    query: '{ echoInt(n: 2147483648) }',
  },
  {
    id: 'valid-int-variable-with-empty-fraction',
    kind: 'valid',
    query: 'query($n: Int!) { echoInt(n: $n) }',
    rawVariables: { n: '1.0' },
  },
  {
    id: 'valid-int-variable-with-exponent',
    kind: 'valid',
    query: 'query($n: Int!) { echoInt(n: $n) }',
    rawVariables: { n: '-2.5e1' },
  },
  {
    id: 'valid-id-variable-with-empty-fraction',
    kind: 'valid',
    query: 'query($id: ID!) { node(id: $id) { id } }',
    rawVariables: { id: '4.0' },
  },
  {
    id: 'invalid-int-variable-with-fraction',
    kind: 'invalid',
    query: 'query($n: Int!) { echoInt(n: $n) }',
    rawVariables: { n: '1.5' },
  },
  {
    id: 'invalid-int-literal-with-empty-fraction',
    kind: 'invalid',
    query: '{ echoInt(n: 1.0) }',
  },
  {
    id: 'invalid-int32-out-of-range-variable',
    kind: 'invalid',
    query: 'query($n: Int!) { echoInt(n: $n) }',
    variables: { n: 2147483648 },
  },
  {
    id: 'invalid-custom-scalar-literal',
    kind: 'invalid',
    query: '{ echoDate(d: "not-a-date") }',
  },
  {
    id: 'invalid-custom-scalar-variable',
    kind: 'invalid',
    query: 'query($d: Date!) { echoDate(d: $d) }',
    variables: { d: '2026/01/01' },
  },

  // =========================================================================
  // Category C: Execution Semantics (Non-Null bubbling & Serial Mutations)
  // =========================================================================
  {
    id: 'exec-nullable-resolver-error',
    kind: 'exec',
    query: '{ ping boomNullable }',
  },
  {
    id: 'exec-non-null-bubble-to-root',
    kind: 'exec',
    query: '{ ping boomRoot }',
  },
  {
    id: 'exec-non-null-bubble-to-nullable-ancestor',
    kind: 'exec',
    query: '{ ping nestedBubble { id strictTag } }',
  },
  {
    id: 'exec-non-null-bubble-deep-stops-at-nullable',
    kind: 'exec',
    query: '{ deepBubble { id name brokenBox { mustExist } } }',
  },
  {
    id: 'exec-list-element-non-null-bubble-to-nullable-list',
    kind: 'exec',
    query: '{ ping boomListItem }',
  },
  {
    id: 'exec-list-element-non-null-bubble-to-root',
    kind: 'exec',
    query: '{ ping boomNonNullListItem }',
  },
  {
    id: 'exec-serial-root-mutations',
    kind: 'exec',
    query:
      'mutation { first: recordStep(label: "A") { step label counter } second: recordStep(label: "B") { step label counter } third: recordStep(label: "C") { step label counter } }',
  },
  {
    id: 'exec-serial-root-mutations-with-error',
    kind: 'exec',
    query:
      'mutation { a: recordStep(label: "A") { step label } b: failStep(label: "B") { step label } c: recordStep(label: "C") { step label } }',
  },
  {
    id: 'exec-serial-cancel-on-root-bubble',
    kind: 'exec',
    query: 'mutation { a: recordStep(label: "A") { step } b: brokenStep { title: label } c: recordStep(label: "C") { step } }',
  },
  {
    id: 'exec-serial-unselected-error',
    kind: 'exec',
    query: 'mutation { b: brokenStep { step } c: recordStep(label: "C") { step } }',
  },
  {
    id: 'exec-field-order-ten-fields',
    kind: 'exec',
    query:
      '{ zebra: ping mango: ping alpha: ping delta: ping echo: ping bravo: ping kilo: ping juliet: ping hotel: ping foxtrot: ping }',
  },
  {
    id: 'exec-nested-fragment-type-conditions',
    kind: 'exec',
    query: '{ pets { ... on Dog { ...PetName } } } fragment PetName on Pet { name }',
  },
  {
    id: 'exec-merge-fields-across-type-conditions',
    kind: 'exec',
    query: '{ pets { owner { id } ... on Dog { owner { name } } } }',
  },
];

function canonicalize(value) {
  if (Array.isArray(value)) {
    return value.map(canonicalize);
  }
  if (value !== null && typeof value === 'object') {
    const out = {};
    for (const k of Object.keys(value).sort()) {
      out[k] = canonicalize(value[k]);
    }
    return out;
  }
  return value;
}

function deepEqual(a, b) {
  return JSON.stringify(canonicalize(a)) === JSON.stringify(canonicalize(b));
}

// Introspection may list fields in any order.
function sortByName(value) {
  if (Array.isArray(value)) {
    return value.map(sortByName).sort((a, b) => String(a?.name).localeCompare(String(b?.name)));
  }
  if (value !== null && typeof value === 'object') {
    return mapValues(value, sortByName);
  }
  return value;
}

function deepEqualOrdered(a, b) {
  return JSON.stringify(a) === JSON.stringify(b);
}

function extractErrorPaths(result) {
  const errs = result?.errors;
  if (!Array.isArray(errs)) return [];
  return errs.map((e) => e.path ?? null);
}


function createPrng(seed) {
  let state = seed >>> 0;
  return function next() {
    state = (state + 0x6D2B79F5) >>> 0;
    let t = Math.imul(state ^ (state >>> 15), 1 | state);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

function generateSeededCases(seed, totalCount) {
  const rand = createPrng(seed);
  const pick = (arr) => arr[Math.floor(rand() * arr.length)];
  const chance = (p) => rand() < p;
  const generated = [];

  const maybeAlias = (idx) => (chance(0.45) ? `a${idx}_${Math.floor(rand() * 4)}: ` : '');
  const maybeTags = () => {
    const r = rand();
    if (r < 0.55) return '';
    if (r < 0.8) return ` @tag(name: "t${Math.floor(rand() * 5)}")`;
    return ` @tag(name: "t1") @tag(name: "t2")`;
  };

  for (let i = 0; i < totalCount; i += 1) {
    const id = `fuzz-seed${seed}-${String(i + 1).padStart(3, '0')}`;

    // Every 8th case tests invalid combinations (non-repeatable directive dup, bad fragment spread, @oneOf, bad var)
    if (i % 8 === 7) {
      const invalidVariant = Math.floor(i / 8) % 5;
      if (invalidVariant === 0) {
        generated.push({
          id,
          kind: 'invalid',
          query: `{ ping @include(if: true) @include(if: ${chance(0.5)}) }`,
        });
      } else if (invalidVariant === 1) {
        generated.push({
          id,
          kind: 'invalid',
          query: `{ user(id: "u-alice") { id ... on Dog { name } } }`,
        });
      } else if (invalidVariant === 2) {
        generated.push({
          id,
          kind: 'invalid',
          query: 'query($by: UserLookup!) { lookupUser(by: $by) { id } }',
          variables: chance(0.5) ? { by: {} } : { by: { id: 'u-alice', name: 'Alice' } },
        });
      } else if (invalidVariant === 3) {
        generated.push({
          id,
          kind: 'invalid',
          query: 'query($unused: Int = 1) { ping }',
          variables: {},
        });
      } else {
        generated.push({
          id,
          kind: 'invalid',
          query: 'query($d: Date = "2026-09-01") { echoDate(d: $d) }',
          variables: { d: 'not-a-valid-date' },
        });
      }
      continue;
    }

    const useIncVar = chance(0.6);
    const useSkpVar = chance(0.6);
    const useLimVar = chance(0.5);
    const useRoleVar = chance(0.4);
    const varDefs = [];
    const vars = {};
    const fragments = [];
    let fragSeq = 0;

    const dirCond = () => {
      const parts = [];
      if (chance(0.35)) {
        if (useIncVar) {
          parts.push('@include(if: $inc)');
        } else {
          parts.push(`@include(if: ${chance(0.7)})`);
        }
      }
      if (chance(0.35)) {
        if (useSkpVar) {
          parts.push('@skip(if: $skp)');
        } else {
          parts.push(`@skip(if: ${chance(0.3)})`);
        }
      }
      const tagStr = maybeTags();
      if (tagStr) parts.push(tagStr.trim());
      return parts.length > 0 ? ' ' + parts.join(' ') : '';
    };

    const userLeaf = () => pick(['id', 'name', 'role', 'nickname', 'joinedOn', '__typename']);
    const buildUserSel = (depth, allowBroken) => {
      const fields = [`${maybeAlias(1)}${userLeaf()}${dirCond()}`, `${maybeAlias(2)}${userLeaf()}${dirCond()}`];
      if (depth < 2 && chance(0.45)) {
        const fk = pick(['friends', 'nullableFriends']);
        fields.push(`${maybeAlias(3)}${fk}${dirCond()} { id name ${chance(0.5) ? 'role' : '__typename'} }`);
      }
      if (allowBroken && chance(0.25)) {
        fields.push(chance(0.5) ? `${maybeAlias(4)}strictTag${dirCond()}` : `${maybeAlias(4)}brokenBox${dirCond()} { mustExist }`);
      }
      if (chance(0.4)) {
        fields.push(`... on Named${dirCond()} { ${maybeAlias(5)}name }`);
      }
      if (chance(0.35)) {
        fragSeq += 1;
        const fn = `UF_${i}_${fragSeq}`;
        fragments.push(`fragment ${fn} on User${maybeTags()} { ${maybeAlias(6)}id ${maybeAlias(7)}role }`);
        fields.push(`...${fn}${dirCond()}`);
      }
      return `{ ${fields.join(' ')} }`;
    };

    const roots = [];
    const numRoots = 1 + Math.floor(rand() * 3);
    let usedLim = false;
    let usedRole = false;

    for (let r = 0; r < numRoots; r += 1) {
      const choice = Math.floor(rand() * 8);
      const al = `r${r}_${Math.floor(rand() * 3)}: `;
      if (choice === 0) {
        roots.push(`${al}ping${dirCond()}`);
      } else if (choice === 1) {
        const uid = pick(['u-alice', 'u-bob', 'u-missing']);
        roots.push(`${al}user(id: "${uid}")${dirCond()} ${buildUserSel(1, false)}`);
      } else if (choice === 2) {
        const limArg = useLimVar ? (usedLim = true, '$lim') : String(pick([1, 2, 5]));
        const roleArg = useRoleVar ? (usedRole = true, ', filter: { role: $role }') : (chance(0.4) ? `, filter: { role: ${pick(['ADMIN', 'EDITOR'])} }` : '');
        roots.push(`${al}users(limit: ${limArg}${roleArg})${dirCond()} ${buildUserSel(1, false)}`);
      } else if (choice === 3) {
        const nid = pick(['u-alice', 'u-bob', 'a-1', 'none']);
        let articlePart = `... on Article${dirCond()} { title publishedOn tags author { id name } }`;
        if (chance(0.4)) {
          fragSeq += 1;
          const fn = `AF_${i}_${fragSeq}`;
          fragments.push(`fragment ${fn} on Article${maybeTags()} { id title tags }`);
          articlePart = `...${fn}${dirCond()}`;
        }
        roots.push(`${al}node(id: "${nid}")${dirCond()} { id __typename ... on Named${dirCond()} { name } ... on User${dirCond()} ${buildUserSel(2, false)} ${articlePart} }`);
      } else if (choice === 4) {
        let petBody = `__typename name owner { id name } ... on Dog${dirCond()} { toy { mustExist oldLabel } } ... on Cat${dirCond()} { vet { id name } }`;
        if (chance(0.4)) {
          fragSeq += 1;
          const fn = `PF_${i}_${fragSeq}`;
          fragments.push(`fragment ${fn} on Pet${maybeTags()} { name owner { id } }`);
          petBody += ` ...${fn}${dirCond()}`;
        }
        roots.push(`${al}pets${dirCond()} { ${petBody} }`);
      } else if (choice === 5) {
        const term = pick(['a', 'b', 'GraphQL', 'zzz']);
        fragSeq += 1;
        const sfn = `SF_${i}_${fragSeq}`;
        fragments.push(`fragment ${sfn} on SearchResult${maybeTags()} { __typename ... on User { id name role } ... on Article { id title tags } }`);
        roots.push(`${al}search(term: "${term}")${dirCond()} { ...${sfn}${dirCond()} ... on Node${dirCond()} { id } }`);
      } else if (choice === 6) {
        const bubbleRoot = pick(['nestedBubble', 'deepBubble']);
        roots.push(`${al}${bubbleRoot}${dirCond()} ${buildUserSel(1, true)}`);
      } else {
        const errField = pick(['boomNullable', 'boomListItem']);
        roots.push(`${al}${errField}${dirCond()}`);
      }
    }

    const bodyStr = `{ ${roots.join(' ')} } ${fragments.join(' ')}`;
    if (bodyStr.includes('$inc')) {
      varDefs.push(chance(0.5) ? '$inc: Boolean! = true' : '$inc: Boolean = true');
      if (chance(0.7)) vars.inc = chance(0.65);
    }
    if (bodyStr.includes('$skp')) {
      varDefs.push(chance(0.5) ? '$skp: Boolean! = false' : '$skp: Boolean = false');
      if (chance(0.7)) vars.skp = chance(0.35);
    }
    if (usedLim) {
      varDefs.push('$lim: Int = 2');
      if (chance(0.6)) vars.lim = pick([0, 1, 2, 5]);
    }
    if (usedRole) {
      varDefs.push('$role: Role = ADMIN');
      if (chance(0.6)) vars.role = pick(['ADMIN', 'EDITOR', 'MEMBER']);
    }

    const opHeader = varDefs.length > 0
      ? `query FuzzOp_${i}(${varDefs.join(', ')})${maybeTags()}`
      : `query FuzzOp_${i}${maybeTags()}`;

    generated.push({
      id,
      kind: 'exec',
      query: `${opHeader} ${bodyStr}`.trim(),
      variables: vars,
    });
  }
  return generated;
}

const oracleSeed = Number(process.env.ORACLE_SEED ?? 20260901);
const oracleCount = Number(process.env.ORACLE_COUNT ?? 200);
testCases.push(...generateSeededCases(oracleSeed, oracleCount));

// rawVariables holds JSON number texts that JSON.stringify would normalize, so
// both engines read the same spelling (1.0 rather than 1).
const mapValues = (obj, f) => Object.fromEntries(Object.entries(obj).map(([k, v]) => [k, f(v)]));
const wireVariables = new Map();
for (const tc of testCases) {
  if (tc.rawVariables !== undefined) {
    wireVariables.set(tc.id, mapValues(tc.rawVariables, JSON.rawJSON));
    tc.variables = mapValues(tc.rawVariables, JSON.parse);
  }
}

// 1. Run all cases against graphql-js
const jsResults = new Map();
for (const tc of testCases) {
  mutationCounter = 0;
  const raw = graphqlSync({
    schema,
    source: tc.query,
    variableValues: tc.variables,
    operationName: tc.operationName,
  });
  const plain = { mutationCount: mutationCounter };
  if ('data' in raw) plain.data = raw.data;
  if (raw.errors && raw.errors.length > 0) {
    plain.errors = raw.errors.map((e) => ({
      message: e.message,
      ...(e.path ? { path: e.path } : {}),
    }));
  }
  jsResults.set(tc.id, plain);
}

// 2. Run all cases against grafir via clojure -M:oracle -m runner
const payload = JSON.stringify({
  cases: testCases.map(({ id, query, variables, operationName }) => ({
    id,
    query,
    ...(variables !== undefined ? { variables: wireVariables.get(id) ?? variables } : {}),
    ...(operationName !== undefined ? { operationName } : {}),
  })),
});

const proc = spawnSync('clojure', ['-M:oracle', '-m', 'runner'], {
  cwd: repoRoot,
  input: payload,
  encoding: 'utf8',
  maxBuffer: 20 * 1024 * 1024,
});

if (proc.status !== 0) {
  console.error('grafir runner failed with exit code:', proc.status);
  console.error('STDOUT:', proc.stdout);
  console.error('STDERR:', proc.stderr);
  process.exit(1);
}

let grafirParsed;
try {
  grafirParsed = JSON.parse(proc.stdout.trim());
} catch (err) {
  console.error('Failed to parse grafir runner JSON output:', err.message);
  console.error('RAW STDOUT:', proc.stdout);
  console.error('RAW STDERR:', proc.stderr);
  process.exit(1);
}

const grafirResults = new Map();
for (const entry of grafirParsed.results) {
  grafirResults.set(entry.id, entry.result);
}

// 3. Compare differentially
let passed = 0;
let failed = 0;
const failures = [];

for (const tc of testCases) {
  const jsRes = jsResults.get(tc.id);
  const grRes = grafirResults.get(tc.id);

  let ok = true;
  let reason = '';

  if (tc.kind === 'valid') {
    const jsHasErr = Array.isArray(jsRes.errors) && jsRes.errors.length > 0;
    const grHasErr = Array.isArray(grRes.errors) && grRes.errors.length > 0;
    if (jsHasErr || grHasErr) {
      ok = false;
      reason = `Expected no errors (jsErrors=${jsHasErr}, grafirErrors=${grHasErr})`;
    } else if (tc.unordered
      ? !deepEqual(sortByName(jsRes.data), sortByName(grRes.data))
      : !deepEqualOrdered(jsRes.data, grRes.data)) {
      ok = false;
      reason = 'Data mismatch';
    }
  } else if (tc.kind === 'invalid') {
    const jsHasErr = Array.isArray(jsRes.errors) && jsRes.errors.length > 0;
    const grHasErr = Array.isArray(grRes.errors) && grRes.errors.length > 0;
    if (!jsHasErr || !grHasErr) {
      ok = false;
      reason = `Both must reject with errors (jsErrors=${jsHasErr}, grafirErrors=${grHasErr})`;
    } else if (jsRes.data !== undefined && jsRes.data !== null) {
      ok = false;
      reason = 'Unexpected non-null data in graphql-js for invalid query';
    } else if (grRes.data !== undefined && grRes.data !== null) {
      ok = false;
      reason = 'Unexpected non-null data in grafir for invalid query';
    }
  } else if (tc.kind === 'exec') {
    const jsPaths = extractErrorPaths(jsRes);
    const grPaths = extractErrorPaths(grRes);
    if (!deepEqualOrdered(jsRes.data, grRes.data)) {
      ok = false;
      reason = 'Data mismatch';
    } else if (!deepEqual(jsPaths, grPaths)) {
      ok = false;
      reason = `Error paths mismatch: js=${JSON.stringify(jsPaths)} vs grafir=${JSON.stringify(grPaths)}`;
    }
  }

  if (ok && jsRes.mutationCount !== grRes.mutationCount) {
    ok = false;
    reason = 'Different number of root mutation resolver calls';
  }

  if (ok) {
    passed += 1;
  } else {
    failed += 1;
    failures.push({ id: tc.id, kind: tc.kind, reason, jsRes, grRes });
  }
}

console.log(`GraphQL-js Differential Oracle: ${passed}/${testCases.length} passed, ${failed} failed.`);

if (failures.length > 0) {
  console.error('\nDiscrepancies:');
  for (const f of failures) {
    console.error(`  [FAIL] ${f.id} (${f.kind}): ${f.reason}`);
    console.error(`    graphql-js: ${JSON.stringify(f.jsRes)}`);
    console.error(`    grafir    : ${JSON.stringify(f.grRes)}`);
  }
  process.exit(1);
}
