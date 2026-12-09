grammar Slang;

program
    : topLevelStatement* EOF
    ;

topLevelStatement
    : classDef
    | functionDef
    | statement
    ;

classDef
    : 'class' IDENT '(' classFieldList? ')' classBody?
    ;

classFieldList
    : classField (',' classField)*
    ;

classField
    : ('let' | 'var') IDENT ':' type
    ;

classBody
    : '{' methodDef* '}'
    ;

methodDef
    : 'fn' IDENT '(' paramList? ')' ':' type block
    ;

statement
    : letStmt
    | varStmt
    | assignStmt
    | memberAssignStmt
    | indexAssignStmt
    | printStmt
    | ifStmt
    | whileStmt
    | forStmt
    | breakStmt
    | continueStmt
    | returnStmt
    | memberCallStmt
    | callStmt
    ;

letStmt
    : 'let' IDENT ':' type '=' expr ';'
    ;

varStmt
    : 'var' IDENT ':' type '=' expr ';'
    ;

assignStmt
    : IDENT '=' expr ';'
    ;

memberAssignStmt
    : expr '.' IDENT '=' expr ';'
    ;

indexAssignStmt
    : expr '[' expr ']' '=' expr ';'
    ;

printStmt
    : 'print' '(' expr ')' ';'
    ;

ifStmt
    : 'if' '(' expr ')' block ('else' block)?
    ;

whileStmt
    : 'while' '(' expr ')' block
    ;

forStmt
    : 'for' '(' forInit? ';' expr? ';' forUpdate? ')' block
    ;

forInit
    : forVarDecl
    | forAssign
    | forIndexAssign
    | forCall
    ;

forUpdate
    : forAssign
    | forIndexAssign
    | forCall
    ;

forVarDecl
    : ('let' | 'var') IDENT ':' type '=' expr
    ;

forAssign
    : IDENT '=' expr
    ;

forIndexAssign
    : expr '[' expr ']' '=' expr
    ;

forCall
    : IDENT '(' argList? ')'
    ;

breakStmt
    : 'break' ';'
    ;

continueStmt
    : 'continue' ';'
    ;

functionDef
    : 'fn' IDENT '(' paramList? ')' ':' type block
    ;

paramList
    : param (',' param)*
    ;

param
    : IDENT ':' type
    ;

returnStmt
    : 'return' expr? ';'
    ;

callStmt
    : IDENT '(' argList? ')' ';'
    ;

memberCallStmt
    : expr '.' IDENT '(' argList? ')' ';'
    ;

block
    : '{' statement* '}'
    ;

expr
    : TRUE                               # BoolTrueExpr
    | FALSE                              # BoolFalseExpr
    | 'this'                             # ThisExpr
    | '!' expr                           # NotExpr
    | expr '.' IDENT '(' argList? ')'    # MemberCallExpr
    | expr '.' IDENT                     # MemberAccessExpr
    | expr '[' expr ']'                  # IndexExpr
    | expr op=('*'|'/'|'%') expr         # MulDivExpr
    | expr op=('+'|'-') expr             # AddSubExpr
    | expr op=('>'|'>='|'<'|'<=') expr   # ComparisonExpr
    | expr op=('=='|'!=') expr           # EqualityExpr
    | expr op='&&' expr                  # AndExpr
    | expr op='||' expr                  # OrExpr
    | '(' expr ')'                       # ParenExpr
    | IDENT '(' argList? ')'             # CallExpr
    | listLiteral                        # ListExpr
    | STRING_LITERAL                     # StringExpr
    | FLOAT                              # FloatExpr
    | NUMBER                             # NumberExpr
    | IDENT                              # VariableExpr
    ;

argList
    : expr (',' expr)*
    ;

listLiteral
    : '[' (expr (',' expr)*)? ']'
    ;

type
    : simpleType ('[' type (',' type)* ']')?
    ;

simpleType
    : 'Int'
    | 'Float'
    | 'String'
    | 'Bool'
    | 'Void'
    | 'List'
    | IDENT
    ;

TRUE : 'true';
FALSE : 'false';

IDENT
    : [a-zA-Z_][a-zA-Z_0-9]*
    ;

STRING_LITERAL
    : '"' (~["\\\r\n] | '\\' [tnr"\\])* '"'
    ;

FLOAT
    : [0-9]+ '.' [0-9]+
    | [0-9]+ 'e' [+-]? [0-9]+
    | [0-9]+ '.' [0-9]+ 'e' [+-]? [0-9]+
    ;

NUMBER
    : [0-9]+
    ;

WS
    : [ \t\r\n]+ -> skip
    ;

COMMENT
    : '//' ~[\r\n]* -> skip
    ;

LINE_COMMENT
    : '/*' .*? '*/' -> skip
    ;
